package org.zooway.control.observability.inference.query

import org.zooway.control.http.badInput
import org.zooway.control.observability.inference.model.inferenceStorageMinute
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/** Mutable only while constructing one request page. Both PG and cross-store lookups use these predicates. */
internal class RequestPageFilters(
    val args: MutableMap<String, Any>,
    days: String,
    filters: Map<String, String>,
    owner: UUID?,
    captureEnabled: Boolean,
    bodySince: Instant,
    auditSince: Instant,
    oldest: Instant,
) {
    val where = mutableListOf("r.finished AND NOT r.deleted", "r.occurred_at>=:from", "r.occurred_at<:to", days)
    var bodyPresent: String? = null
        private set
    val scoped: Boolean

    init {
        if (owner == null && captureEnabled && bodySince < auditSince && oldest < auditSince) {
            args["auditSince"] = Timestamp.from(auditSince)
            args["bodySince"] = Timestamp.from(bodySince)
            args["retainedStorageFrom"] = Timestamp.from(inferenceStorageMinute(bodySince))
            bodyPresent = """(r.occurred_at>=:auditSince OR EXISTS (SELECT FROM report_inference_frame p WHERE p.request_id=r.request_id
                AND p.piece=0 AND NOT p.deleted AND p.storage_at>=:retainedStorageFrom AND p.occurred_at>=:bodySince))"""
        }
        filters["teamId"]?.takeIf(String::isNotBlank)?.let {
            where += "r.team_id=:teamId"
            args["teamId"] = it
        }
        filters["keyId"]?.takeIf(String::isNotBlank)?.let {
            where += "r.key_id<>'' AND r.key_id=:keyId"
            args["keyId"] = it
        }
        val initialPredicates = where.size
        if (owner == null) adminFilters(filters.filterValues(String::isNotBlank))
        if (owner != null) {
            // Only the public name on the member's finished request is visible. Never probe route or attempt metadata.
            filters["publicModel"]?.takeIf(String::isNotBlank)?.let {
                where += "r.public_model=:publicModel"
                args["publicModel"] = it
            }
            args["owner"] = owner.toString()
            args["cutoff"] = Timestamp.from(oldest)
            args["retainedStorageFrom"] = Timestamp.from(inferenceStorageMinute(oldest))
            where += "r.user_id=:owner AND r.key_id<>''"
            bodyPresent = """EXISTS (SELECT FROM report_inference_frame p WHERE p.request_id=r.request_id
                AND p.piece=0 AND NOT p.deleted AND p.storage_at>=:retainedStorageFrom AND p.occurred_at>=:cutoff)"""
        }
        if (owner != null && filters["outcome"] == "unknown") where += "r.http_status=-1"
        else filters["outcome"]?.takeIf(String::isNotBlank)?.let { where += when (it) {
            "ok" -> "r.http_status BETWEEN 100 AND 399"
            "error" -> "r.http_status>=400"
            else -> badInput("Invalid outcome")
        } }
        scoped = where.size > initialPredicates || args.containsKey("teamId") || args.containsKey("keyId")
    }

    fun rank(filters: Map<String,String>): String? = when (filters["sort"]) {
            "duration_desc" -> "r.duration_ms"
            "ttft_desc" -> """coalesce((r.attempt_stats->r.attempt_id->>'ttftMs')::bigint,(SELECT (e.payload::json->>'ttftMs')::bigint FROM report_trace_event e WHERE $TRACE_REQUEST
                AND e.attempt_id=r.attempt_id AND e.service='protocol' AND e.event_name='upstream_attempt_finished'
                ORDER BY e.occurred_at DESC LIMIT 1))"""
            null, "time_desc" -> null
            else -> badInput("Invalid request sort")
        }

    private fun adminFilters(filters: Map<String, String>) {
        fun add(field: String, predicate: String) {
            filters[field]?.let { where += predicate; args[field] = it }
        }
        add("publicModel", """(r.public_model=:publicModel OR (r.public_model='' AND (
            EXISTS (SELECT FROM jsonb_each(r.route_stats) s WHERE s.value->>'publicModel'=:publicModel)
            OR EXISTS (SELECT FROM jsonb_each(r.attempt_stats) s WHERE s.value->>'publicModel'=:publicModel)
            OR EXISTS (SELECT FROM report_trace_event e WHERE $TRACE_REQUEST AND e.public_model=:publicModel))))""")
        add("endpointId", """(EXISTS (SELECT FROM jsonb_each(r.route_stats) s WHERE strpos(lower(s.value->>'endpointId'),lower(:endpointId))>0)
            OR EXISTS (SELECT FROM jsonb_each(r.attempt_stats) s WHERE strpos(lower(s.value->>'endpointId'),lower(:endpointId))>0)
            OR EXISTS (SELECT FROM report_trace_event e WHERE $TRACE_REQUEST AND strpos(lower(e.endpoint_id),lower(:endpointId))>0))""")
        add("businessId", """(EXISTS (SELECT FROM jsonb_each(r.route_stats) s WHERE strpos(lower(s.value->>'businessId'),lower(:businessId))>0)
            OR EXISTS (SELECT FROM report_trace_event e WHERE $TRACE_REQUEST AND e.service='gateway'
            AND e.event_name='gateway_route_selected' AND strpos(lower(e.payload::json->>'businessId'),lower(:businessId))>0))""")
        add("authKey", """(strpos(lower(r.key_id),lower(:authKey))>0 OR r.key_id IN (SELECT k.id::text FROM account_api_key k
            WHERE strpos(lower(k.key_prefix),lower(:authKey))>0))""")
        filters["stream"]?.let {
            if (it != "true" && it != "false") badInput("Invalid stream filter")
            add("stream", """(r.attempt_stats->r.attempt_id->>'streaming'=:stream OR EXISTS (SELECT FROM report_trace_event e
                WHERE $TRACE_REQUEST AND e.attempt_id=r.attempt_id AND e.service='protocol' AND e.payload::json->>'streaming'=:stream))""")
        }
        for ((field, op) in mapOf("durationMin" to ">=", "durationMax" to "<=")) {
            filters[field]?.let { value ->
                args[field] = value.toLongOrNull()?.takeIf { it >= 0 } ?: badInput("Invalid duration")
                where += "nullif(r.duration_ms,-1) $op :$field"
            }
        }
    }

    fun keyword(matches: Set<String>) {
        val externalMatch = if (matches.isEmpty()) "" else {
            args["externalMatches"] = matches.toTypedArray()
            "OR r.request_id = ANY(CAST(:externalMatches AS text[]))"
        }
        // Join consecutive transport pieces only. If piece 1 has not arrived, the end of 0 is not adjacent to the start of 2.
        where += """(EXISTS (SELECT FROM (
            SELECT p.*,p.piece-row_number() OVER (PARTITION BY p.attempt_id,p.event_name,p.event_index ORDER BY p.piece) AS run
            FROM report_inference_frame p WHERE p.request_id=r.request_id AND NOT p.deleted AND p.elastic_id=''
            AND p.event_name<>'send_to_provider_delta' AND p.storage_at>=:storageFrom AND p.storage_at<:storageTo
            AND p.occurred_at>=:bodySince AND p.occurred_at<:to) parts GROUP BY attempt_id,event_name,event_index,run
            HAVING position(convert_to(CAST(:keyword AS text),'UTF8') IN string_agg(body,''::bytea ORDER BY piece))>0) $externalMatch)"""
    }

    private companion object {

        const val TRACE_REQUEST = """NOT e.deleted AND e.request_id=r.request_id AND e.event_day BETWEEN
            least(DATE '1970-01-01'+(r.request_bucket/8640)::int,(r.occurred_at AT TIME ZONE 'UTC')::date)-1
            AND greatest(DATE '1970-01-01'+(r.request_bucket/8640)::int,(r.occurred_at AT TIME ZONE 'UTC')::date)+1"""
    }
}
