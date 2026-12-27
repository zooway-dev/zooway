package org.zooway.control.observability.traffic

import org.zooway.control.accounts.auth.PORTAL_MEMBERS
import org.zooway.control.accounts.portal.requirePortalMember
import org.zooway.control.accounts.store.DIAGNOSTIC_TEAM_IDS
import org.zooway.control.config.DeploymentTime
import org.zooway.control.http.HistoryWindow
import org.zooway.control.observability.analytics.ErrorDistribution
import org.zooway.control.observability.analytics.ObservedTraffic
import org.zooway.control.observability.analytics.TrafficBreakdown
import org.zooway.control.observability.analytics.trafficDiagnosis
import org.zooway.control.observability.analytics.trafficWindow
import org.zooway.control.observability.store.requestHistoryDays
import org.zooway.control.observability.traffic.model.TrafficWindow
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

@Component
internal class TrafficQuery(private val db: JdbcTemplate) {
    private val sql = NamedParameterJdbcTemplate(db)

    fun timing(user: UUID, team: UUID, requestId: String): Map<String, Any?> {
        db.requirePortalMember(user, team)
        val cutoff = DeploymentTime.startOfDay(Instant.now(), 29)
        val times = sql.queryForList("""SELECT coalesce(g.attempt_stats->g.attempt_id->>'ttftMs',p.ttft) AS ttft
            FROM report_model_request g JOIN account_api_key k ON k.id::text=g.key_id
            LEFT JOIN LATERAL (SELECT e.payload::json->>'ttftMs' AS ttft,true AS observed FROM report_trace_event e
                WHERE e.request_id=g.request_id AND e.attempt_id=g.attempt_id AND e.event_day>=:firstDay AND e.occurred_at>=:cutoff
                AND e.service='protocol' AND e.event_name='upstream_attempt_finished' AND NOT e.deleted
                ORDER BY e.occurred_at DESC LIMIT 1) p ON NOT jsonb_exists(g.attempt_stats,g.attempt_id)
            WHERE g.request_id=:request AND g.team_id=:teamText AND k.team_id=:team AND k.user_id=:user
            AND g.occurred_at>=:cutoff AND g.finished AND NOT g.deleted AND NOT k.deleted
            AND (jsonb_exists(g.attempt_stats,g.attempt_id) OR p.observed) LIMIT 1""", mapOf("team" to team, "teamText" to team.toString(), "user" to user, "request" to requestId,
                "firstDay" to cutoff.atZone(ZoneOffset.UTC).toLocalDate(), "cutoff" to Timestamp.from(cutoff)))
        return mapOf("ready" to times.isNotEmpty(), "ttftMs" to (times.firstOrNull()?.get("ttft")?.toString()?.toLongOrNull() ?: -1L))
    }

    @Transactional(readOnly = true, timeout = 5, isolation = Isolation.REPEATABLE_READ)
    fun tenant(owner: UUID, team: UUID, range: String, keyIds: List<UUID>?, window: HistoryWindow? = null): Map<String, Any> {
        db.requirePortalMember(owner, team)
        val period = trafficWindow(range, Instant.now(), window)
        return overview(period, mapOf("teamId" to team.toString()), owner, keyIds.orEmpty(), window)
    }

    fun hasLocalHistory(window: TrafficWindow): Boolean =
        sql.queryForObject("""SELECT EXISTS(SELECT FROM report_trace_event
            WHERE event_day BETWEEN :first AND :last AND occurred_at>=:from AND occurred_at<:to
            AND service='gateway' AND event_name='gateway_request_finished' AND NOT deleted)""",
            mapOf("first" to window.from.atZone(ZoneOffset.UTC).toLocalDate(),"last" to window.to.atZone(ZoneOffset.UTC).toLocalDate(),
                "from" to Timestamp.from(window.from),"to" to Timestamp.from(window.to)),Boolean::class.java) == true

    fun overview(window: TrafficWindow, filters: Map<String, String>, owner: UUID?, keys: List<UUID>,
                 absolute: HistoryWindow?, details: Boolean = true, headline: Map<String, Any>? = null): Map<String, Any> {
        val calls = TrafficCalls(sql, window, filters, owner, keys, absolute)
        val groups = calls.groups(details)
        val breakdown = TrafficBreakdown(window, groups)
        val base = headline ?: breakdown.overview()
        if (!details) return base
        val switches = if (owner == null) calls.failovers() else emptyMap()
        val result = breakdown.withDetails(base, calls.slow(), owner == null, switches, filters["endpointId"])
        if (owner != null) return result
        return result + ("diagnosis" to calls.diagnosis(groups.getValue("total").single()))
    }
}

/** One row per public request. All three reporting modes persist these audit facts in PostgreSQL. */
private class TrafficCalls(
    private val sql: NamedParameterJdbcTemplate, window: TrafficWindow, filters: Map<String, String>,
    owner: UUID?, keys: List<UUID>, absolute: HistoryWindow?,
) {
    private val args = mutableMapOf<String, Any>("from" to (absolute?.fromSql ?: Timestamp.from(window.from)),
        "to" to (absolute?.toSql ?: Timestamp.from(window.to)),
        "step" to window.step, "firstDay" to window.from.atZone(ZoneOffset.UTC).toLocalDate().minusDays(1),
        "lastDay" to window.to.atZone(ZoneOffset.UTC).toLocalDate().plusDays(1))
    private val admin = owner == null
    private val requestDays = requestHistoryDays(sql.jdbcTemplate, window.from, window.to, args, "g")
    private val calls: String

    init {
        val where = mutableListOf("g.finished AND NOT g.deleted", "g.occurred_at>=:from AND g.occurred_at<:to", requestDays)
        val route = mutableListOf<String>()
        for ((name, column) in mapOf("teamId" to "g.team_id", "userId" to "g.user_id", "keyId" to "g.key_id")) {
            filters[name]?.let { where += "$column=:$name"; args[name] = it }
        }
        val model = "coalesce(nullif(r.public_model,''),nullif(g.public_model,''),p.data->>'publicModel','')"
        val endpoint = "coalesce(nullif(r.endpoint_id,''),p.data->>'endpointId')"
        for ((name, column) in mapOf("publicModel" to model, "endpointId" to endpoint,
            "businessId" to "r.business")) {
            filters[name]?.let { route += "$column=:$name"; args[name] = it }
        }
        if (owner != null) {
            args["owner"] = owner
            where += """EXISTS (SELECT FROM account_api_key owned JOIN $PORTAL_MEMBERS m USING (team_id,user_id)
                JOIN account_team t ON t.id=owned.team_id WHERE owned.id::text=g.key_id AND owned.team_id=CAST(:teamId AS uuid)
                AND owned.user_id=:owner AND NOT owned.deleted AND NOT m.deleted AND NOT t.deleted)"""
            if (keys.isNotEmpty()) {
                where += "g.key_id IN (:keys)"
                args["keys"] = keys.map(UUID::toString)
            }
        }
        // Join once to the selected request IDs. Short windows can use the request indexes; longer ones can hash join
        // the intersecting day partitions. DISTINCT ON keeps a replay at a UTC boundary from multiplying calls.
        val finalEvents = """FROM finished f JOIN report_trace_event e ON e.request_id=f.request_id AND e.attempt_id=f.attempt_id
            WHERE NOT e.deleted AND e.event_day BETWEEN :firstDay AND :lastDay"""
        val routeFilter = if (route.isEmpty()) "" else route.joinToString(" AND ", prefix = "WHERE ")
        calls = """WITH finished AS (
            SELECT g.request_id,g.attempt_id,g.occurred_at,nullif(g.http_status,-1) AS http_status,
                nullif(g.duration_ms,-1) AS duration_ms,g.team_id,g.user_id,g.key_id,g.public_model,g.route_stats,g.attempt_stats
            FROM report_model_request g WHERE ${where.joinToString(" AND ")}
        ), routes AS (
            SELECT f.request_id,r->>'publicModel' AS public_model,r->>'endpointId' AS endpoint_id,r->>'businessId' AS business
            FROM finished f CROSS JOIN LATERAL (SELECT f.route_stats->f.attempt_id AS r) x WHERE r IS NOT NULL
            UNION ALL (SELECT DISTINCT ON (e.request_id) e.request_id,e.public_model,e.endpoint_id,e.payload::json->>'businessId'
            $finalEvents AND NOT jsonb_exists(f.route_stats,f.attempt_id) AND e.service='gateway' AND e.event_name='gateway_route_selected'
            ORDER BY e.request_id,e.occurred_at DESC)
        ), attempts AS (
            SELECT f.request_id,f.attempt_stats->f.attempt_id AS data FROM finished f WHERE jsonb_exists(f.attempt_stats,f.attempt_id)
            UNION ALL (SELECT DISTINCT ON (e.request_id) e.request_id,e.payload::jsonb
            $finalEvents AND NOT jsonb_exists(f.attempt_stats,f.attempt_id) AND e.service='protocol' AND e.event_name='upstream_attempt_finished'
            ORDER BY e.request_id,e.occurred_at DESC)
        ), calls AS (
            SELECT g.request_id,g.attempt_id,g.occurred_at,g.http_status AS status,g.duration_ms,g.team_id,g.user_id,g.key_id,
                floor(extract(epoch FROM (g.occurred_at-CAST(:from AS timestamptz))) / :step)::int AS bucket,
                $model AS model,$endpoint AS endpoint,r.business,g.route_stats,
                p.data->>'providerId' AS provider,(p.data->'streaming')::text='true' AS stream,
                (p.data->>'ttftMs')::bigint AS ttft,
                CASE WHEN a.usage_status IS DISTINCT FROM 'conflicting_records' AND a.usage_status IS DISTINCT FROM 'inconsistent'
                    AND p.data->>'usageFinal' IS DISTINCT FROM 'false' AND p.data->>'reason' IS DISTINCT FROM 'missing_terminal'
                    AND p.data->'reconciliation'->>'status' IN ('consistent','incomplete') THEN p.data->'reconciliation' END AS usage,
                k.name AS key_name,k.key_prefix,t.name AS team_name,u.login AS owner_login,
                t.id IN $DIAGNOSTIC_TEAM_IDS AS diagnostic_team
            FROM finished g LEFT JOIN routes r USING(request_id) LEFT JOIN attempts p USING(request_id)
            LEFT JOIN billing_attempt a ON a.request_id=g.request_id AND a.attempt_id=g.attempt_id AND NOT a.deleted
                AND a.ledger_week=coalesce(billing_uuid_week(g.request_id),
                    (SELECT ledger_week FROM billing_reference_week WHERE kind='request' AND reference=g.request_id),a.ledger_week)
            LEFT JOIN account_api_key k ON k.id::text=g.key_id AND k.team_id::text=g.team_id AND NOT k.deleted
            LEFT JOIN account_team t ON t.id=k.team_id AND NOT t.deleted
            LEFT JOIN account_user u ON u.id=k.user_id AND NOT u.deleted $routeFilter
        )"""
    }

    fun groups(details: Boolean): Map<String, List<Map<String, Any?>>> {
        // GROUPING distinguishes a missing value in a real group from a column omitted by a grouping set.
        val sets = mutableListOf("()", "(bucket,status)", "(status)")
        if (details) sets += listOf("(bucket)", "(model)", "(key_id)", "(model,bucket)", "(model,bucket,status)")
        if (details && admin) sets += listOf("(endpoint)", "(key_id,status)")
        val modelAndKey = if (details) "model,key_id" else "NULL::text AS model,NULL::text AS key_id"
        val endpoint = if (details && admin) "endpoint" else "NULL::text AS endpoint"
        val detailKinds = if (details) """WHEN grouping(model)=0 AND grouping(status)=0 THEN 'modelStatusBucket'
                 WHEN grouping(model)=0 AND grouping(bucket)=0 THEN 'modelBucket'
                 WHEN grouping(model)=0 THEN 'model' WHEN grouping(key_id)=0 AND grouping(status)=0 THEN 'keyStatus'
                 WHEN grouping(key_id)=0 THEN 'key'""" else ""
        val endpointKind = if (details && admin) "WHEN grouping(endpoint)=0 THEN 'endpoint'" else ""
        val detailFields = if (details) """,sum(tokens) AS tokens,count(tokens) AS measured,
            sum(hit) FILTER (WHERE input IS NOT NULL) AS hits,sum(input) FILTER (WHERE hit IS NOT NULL) AS inputs,
            max(key_name) AS name,max(key_prefix) AS prefix,max(team_id) AS team,max(team_name) AS team_name,
            bool_or(diagnostic_team) AS diagnostic_team,
            max(owner_login) AS login,max(provider) AS provider,max(occurred_at) AS latest""" else ""
        val rows = sql.queryForList("""$calls, quantities AS (
            SELECT calls.*,coalesce((usage->>'inputTokens')::numeric,
                (usage->>'cacheHitTokens')::numeric + (usage->>'cacheMissTokens')::numeric) AS input,
                (usage->>'cacheHitTokens')::numeric AS hit FROM calls
        ), measured_calls AS (
            SELECT quantities.*,coalesce((usage->>'totalTokens')::numeric,input + (usage->>'outputTokens')::numeric) AS tokens
            FROM quantities
        ) SELECT CASE $detailKinds $endpointKind
                 WHEN grouping(bucket)=0 AND grouping(status)=0 THEN 'bucketStatus'
                 WHEN grouping(bucket)=0 THEN 'bucket' WHEN grouping(status)=0 THEN 'status' ELSE 'total' END AS kind,
            $modelAndKey,$endpoint,bucket,status,
            count(*) AS requests,count(status) AS known,count(*) FILTER (WHERE status BETWEEN 200 AND 299) AS s2xx,
            count(*) FILTER (WHERE status BETWEEN 400 AND 499) AS s4xx,count(*) FILTER (WHERE status BETWEEN 500 AND 599) AS s5xx,
            round(avg(ttft))::bigint AS ttft,percentile_disc(0.5) WITHIN GROUP(ORDER BY duration_ms) AS p50,
            percentile_disc(0.95) WITHIN GROUP(ORDER BY duration_ms) AS p95,percentile_disc(0.99) WITHIN GROUP(ORDER BY duration_ms) AS p99
            $detailFields FROM measured_calls GROUP BY GROUPING SETS (${sets.joinToString()})""", args)
        return rows.groupBy { it["kind"] as String }
    }

    fun slow(): List<Map<String, Any?>> {
        val adminFields = if (admin) """,endpoint AS "endpointId",team_id AS "teamId",team_name AS "teamName",
            diagnostic_team AS "diagnosticTeam",
            owner_login AS "ownerUser",business AS "businessId" """ else ""
        return sql.queryForList("""$calls, ranked AS (
            (SELECT request_id FROM calls WHERE duration_ms IS NOT NULL ORDER BY duration_ms DESC,request_id LIMIT 100) UNION
            (SELECT request_id FROM calls WHERE ttft IS NOT NULL ORDER BY ttft DESC,request_id LIMIT 100) UNION
            (SELECT request_id FROM calls WHERE status>=400 ORDER BY duration_ms DESC NULLS LAST,request_id LIMIT 100)
        ) SELECT request_id AS "requestId",occurred_at AS "occurredAt",coalesce(status,-1) AS "httpStatus",coalesce(duration_ms,-1) AS "durationMs",
            coalesce(ttft,-1) AS "ttftMs",model AS "publicModel",stream,key_id AS "keyId",key_name AS "keyName",key_prefix AS "keyPrefix"
            $adminFields FROM calls JOIN ranked USING(request_id) ORDER BY duration_ms DESC NULLS LAST,request_id""", args)
    }

    /** All storage modes keep this same audit index. A Prometheus rate estimate is unsuitable for subtracting individual calls. */
    fun diagnosis(selected: Map<String, Any?>): Map<String, Any> {
        val (platform, spread) = checkNotNull(sql.queryForObject("""SELECT count(*) AS total,count(*) FILTER(WHERE g.http_status>=100) AS known,
        count(*) FILTER(WHERE g.http_status BETWEEN 200 AND 299) AS ok,
        count(*) FILTER(WHERE g.http_status BETWEEN 400 AND 499) AS e4,count(*) FILTER(WHERE g.http_status BETWEEN 500 AND 599) AS e5,
        count(DISTINCT nullif(g.key_id,'')) FILTER(WHERE g.http_status BETWEEN 400 AND 599) AS keys,
        count(DISTINCT nullif(g.team_id,'')) FILTER(WHERE g.http_status BETWEEN 400 AND 599) AS teams,
        count(DISTINCT coalesce(nullif(g.route_stats->g.attempt_id->>'endpointId',''),r.endpoint_id,
            nullif(g.attempt_stats->g.attempt_id->>'endpointId',''))) FILTER(WHERE g.http_status BETWEEN 400 AND 599) AS endpoints,
        count(*) FILTER(WHERE g.http_status BETWEEN 400 AND 599 AND g.key_id='') AS missing_keys,
        count(*) FILTER(WHERE g.http_status BETWEEN 400 AND 599 AND g.team_id='') AS missing_teams,
        count(*) FILTER(WHERE g.http_status BETWEEN 400 AND 599 AND coalesce(nullif(g.route_stats->g.attempt_id->>'endpointId',''),
            r.endpoint_id,nullif(g.attempt_stats->g.attempt_id->>'endpointId','')) IS NULL) AS missing_endpoints
        FROM report_model_request g LEFT JOIN LATERAL (
            SELECT nullif(e.endpoint_id,'') AS endpoint_id FROM report_trace_event e WHERE g.http_status BETWEEN 400 AND 599
            AND e.request_id=g.request_id AND e.attempt_id=g.attempt_id AND e.event_day BETWEEN :firstDay AND :lastDay
            AND e.service='gateway' AND e.event_name='gateway_route_selected' AND NOT e.deleted
            ORDER BY e.occurred_at DESC LIMIT 1) r ON NOT jsonb_exists(g.route_stats,g.attempt_id)
        WHERE $requestDays AND g.occurred_at>=:from AND g.occurred_at<:to AND g.finished AND NOT g.deleted""", args) { row: ResultSet, _ ->
            ObservedTraffic(row.getLong("total"), row.getLong("known"), row.getLong("ok"), row.getLong("e4"), row.getLong("e5")) to
                ErrorDistribution(row.getLong("keys"), row.getLong("teams"), row.getLong("endpoints"),
                    row.getLong("missing_keys"),row.getLong("missing_teams"),row.getLong("missing_endpoints"))
        })
        return trafficDiagnosis(platform, spread, selected)
    }

    fun failovers(): Map<String, Long> {
        val rows = sql.queryForList("""$calls, switched AS (
            SELECT c.request_id,r.key AS attempt_id,r.value->>'endpointId' AS endpoint_id FROM calls c,jsonb_each(c.route_stats) r
            WHERE r.key<>c.attempt_id AND r.value->>'endpointId'<>''
            UNION SELECT e.request_id,e.attempt_id,e.endpoint_id FROM calls c JOIN report_trace_event e ON e.request_id=c.request_id AND e.attempt_id<>c.attempt_id
            WHERE e.event_day BETWEEN :firstDay AND :lastDay AND NOT e.deleted AND e.service='gateway'
                AND NOT jsonb_exists(c.route_stats,e.attempt_id) AND e.event_name='gateway_route_selected' AND e.endpoint_id<>'')
            SELECT endpoint_id,count(*) AS switches FROM switched GROUP BY endpoint_id""", args)
        return rows.associate { it["endpoint_id"] as String to it["switches"] as Long }
    }
}
