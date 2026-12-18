package org.zooway.control.observability.archive

import org.zooway.common.observability.GatewayRequestId
import org.zooway.control.config.DeploymentTime
import org.zooway.control.http.HistoryWindow
import org.zooway.control.observability.InferenceReadBudget
import org.zooway.control.observability.auditResponse
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

@Repository
internal class TraceQuery(private val db: JdbcTemplate, private val mapper: ObjectMapper) {
    private val reader = mapper.readerFor(ObjectNode::class.java).with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)

    fun today() = requireNotNull(db.queryForObject("SELECT (now() AT TIME ZONE ?)::date", LocalDate::class.java, DeploymentTime.postgresZone))

    fun request(id: String, cutoff: Instant): List<ObjectNode> =
        db.query("""SELECT payload FROM report_trace_event
            WHERE NOT deleted AND event_day>=? AND occurred_at>=? AND request_id=?
            ORDER BY occurred_at,identity_hash LIMIT 1001""", { row, _ -> mapper.auditResponse(reader.readValue(row.getString(1))) },
            cutoff.atZone(ZoneOffset.UTC).toLocalDate(), Timestamp.from(cutoff), id)

    fun page(ids: List<String>, cutoff: Instant): List<ObjectNode> {
        val windows = ids.map { GatewayRequestId.createdAt(it)?.let { start -> start.epochSecond/10 } }
        val dated = windows.all { it != null }
        val values = ids.indices.joinToString(",") { if (dated) "(?::text,$it,?::bigint)" else "(?::text,$it,NULL::bigint)" }
        val args = ids.indices.flatMap { i -> listOfNotNull<Any>(ids[i], windows[i].takeIf { dated }) } +
            listOf(cutoff.atZone(ZoneOffset.UTC).toLocalDate(), Timestamp.from(cutoff))
        return InferenceReadBudget.local { db.query("""SELECT coalesce(e.payload,json_build_object('service','gateway','event','gateway_request_finished',
            'requestId',r.request_id,'attemptId',r.attempt_id,'teamId',r.team_id,'keyId',r.key_id,'publicModel',r.public_model,
            'httpStatus',r.http_status,'durationMs',r.duration_ms,'api',r.api,'timestamp',r.occurred_at)::text)
            FROM (VALUES $values) AS page(request_id,position,bucket) JOIN report_model_request r ON r.request_id=page.request_id AND r.finished AND NOT r.deleted
            ${if (dated) "AND r.request_bucket=page.bucket" else ""} LEFT JOIN LATERAL
            (SELECT payload,occurred_at,identity_hash FROM report_trace_event WHERE NOT deleted AND request_id=page.request_id
            AND event_day>=? AND occurred_at>=? ORDER BY occurred_at,identity_hash LIMIT 1000) e ON true
            ORDER BY page.position,e.occurred_at,e.identity_hash""", { row, _ -> mapper.auditResponse(reader.readValue(row.getString(1))) }, *args.toTypedArray()) }
    }

    fun events(teamId: String?, model: String?, endpoint: String?, status: Int?, first: Instant,
               window: HistoryWindow, cutoff: Instant, limit: Int): List<ObjectNode> {
        val clauses = mutableListOf("NOT e.deleted", "e.event_day BETWEEN ? AND ?", "e.occurred_at>=?")
        val args = mutableListOf<Any>(first.atZone(ZoneOffset.UTC).toLocalDate(),window.to.minusNanos(1).atZone(ZoneOffset.UTC).toLocalDate(),
            HistoryWindow.sqlBound(first))
        // The day key already excludes midnight. Older PG rows can round the preceding day's last nanosecond to midnight.
        if (window.to != window.to.truncatedTo(ChronoUnit.DAYS)) {
            clauses += "e.occurred_at<?"
            args += window.toSql
        }
        if (teamId != null) {
            // Protocol does not own tenant identity. Use the Gateway's attribution for the same public request.
            clauses.add("""(EXISTS (SELECT FROM report_model_request r WHERE r.request_id=e.request_id AND r.team_id=? AND NOT r.deleted)
                OR EXISTS (SELECT FROM report_trace_event owner WHERE owner.request_id=e.request_id AND NOT owner.deleted
                AND owner.service='gateway' AND owner.team_id=? AND owner.event_day>=? AND owner.occurred_at>=?))""")
            args.addAll(listOf(teamId, teamId, cutoff.atZone(ZoneOffset.UTC).toLocalDate(), Timestamp.from(cutoff)))
        }
        fun filter(clause: String, value: Any?) {
            if (value != null) {
                clauses.add(clause)
                args.add(value)
            }
        }
        filter("e.public_model=?", model)
        filter("e.endpoint_id=?", endpoint)
        filter("e.http_status=?", status)
        args.add(limit + 1)
        val sql = "SELECT e.payload FROM report_trace_event e WHERE " + clauses.joinToString(" AND ") +
            " ORDER BY e.occurred_at DESC,e.identity_hash LIMIT ?"
        return db.query(sql, { row, _ -> mapper.auditResponse(reader.readValue(row.getString(1))) }, *args.toTypedArray())
    }

    fun owned(team: String, cutoff: Instant, ids: Array<String>): Set<String?> {
        val day = cutoff.atZone(ZoneOffset.UTC).toLocalDate()
        // A route captured in PG before a mode change may still be in flight with no completed summary.
        val legacyOwner = """SELECT DISTINCT e.request_id FROM report_trace_event e WHERE e.service='gateway' AND e.team_id=?
            AND NOT e.deleted AND e.event_day>=? AND e.occurred_at>=? AND e.request_id<>''"""
        return db.queryForList("""SELECT request_id FROM report_model_request WHERE team_id=? AND NOT deleted
                AND request_id=ANY(?::text[]) UNION ALL $legacyOwner AND e.request_id=ANY(?::text[])""",String::class.java,
                team,ids,team,day,Timestamp.from(cutoff),ids).toSet()
    }
}
