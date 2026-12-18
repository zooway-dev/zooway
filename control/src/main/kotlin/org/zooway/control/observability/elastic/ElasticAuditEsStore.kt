package org.zooway.control.observability.elastic

import org.zooway.control.observability.traceHttpFields
import org.zooway.control.observability.unavailable
import java.time.Instant
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

/** Restrict ES lookups to request IDs already selected by the caller's PG ownership/time predicate. */
internal fun ElasticLogs.requestsWithBody(requests: List<String>, cutoff: Instant): Set<String> {
    if (requests.isEmpty()) return emptySet()
    val target = targets.requests("inference",requests)
    val filters = listOf(mapOf("terms" to mapOf("requestId" to requests)),mapOf("term" to mapOf("piece" to 0)),
        mapOf("terms" to mapOf("event" to listOf("chat_requesting","gateway_error_response","sse_answer","sse_chunk",
            "received_no_stream_info","send_to_provider","send_to_provider_delta","protocol_error_response"))),
        targets.dates(target,"timestamp",cutoff,null))
    val result = indices.search(target,mapOf("size" to 0,"query" to mapOf("bool" to mapOf("filter" to filters)),
        "aggs" to mapOf("requests" to mapOf("terms" to mapOf("field" to "requestId","size" to requests.size)))))
    return result.path("aggregations").path("requests").path("buckets").mapTo(mutableSetOf()) { it.path("key").asString() }
}

internal fun ElasticLogs.auditEvents(ids: List<String>?, model: String?, endpoint: String?, status: Int?,
                                    from: Instant, to: Instant?, descending: Boolean,
                                    limit: Int): List<ObjectNode> {
    val target = if (ids == null) targets.window("audit",from,to) else targets.requests("audit",ids)
    return indices.search(target,auditQuery(ids,model,endpoint,status,targets.dates(target,"timestamp",from,to),descending,limit))
        .path("hits").path("hits").toList().map { it.path("_source") as ObjectNode }
}

internal fun ElasticLogs.finishedRoutes(ids: List<String>, from: Instant): List<ObjectNode> {
    val target = targets.requests("audit", ids)
    val filters = listOf(mapOf("terms" to mapOf("requestId" to ids)), mapOf("term" to mapOf("service" to "gateway")),
        mapOf("term" to mapOf("event" to "gateway_request_finished")), targets.dates(target, "timestamp", from, null))
    val query = mapOf("size" to ids.size, "_source" to traceHttpFields + "requestId", "track_total_hits" to false,
        "query" to mapOf("bool" to mapOf("filter" to filters)))
    return indices.search(target, query).path("hits").path("hits").toList().map { it.path("_source") as ObjectNode }
}

internal fun ElasticLogs.auditByRequest(ids: List<String>, from: Instant): List<List<ObjectNode>> {
    if (ids.isEmpty()) return emptyList()
    val target = targets.requests("audit",ids)
    val dates = targets.dates(target,"timestamp",from,null)
    return multiSearch(target,ids.map { auditQuery(listOf(it),null,null,null,dates,false,1000) })
        .map { reply -> reply.path("hits").path("hits").toList().map { it.path("_source") as ObjectNode } }
}

/** A large team's event feed only needs its newest matching rows, even if it has millions of requests. */
internal fun ElasticLogs.auditPages(model: String?, endpoint: String?, status: Int?, from: Instant, to: Instant?):
    Sequence<List<ObjectNode>> = sequence {
    val target = targets.window("audit",from,to)
    val query = auditQuery(null,model,endpoint,status,targets.dates(target,"timestamp",from,to),true,512).toMutableMap()
    var previous: JsonNode? = null
    while (true) {
        val hits = indices.search(target,query).path("hits").path("hits")
        if (hits.isEmpty) break
        yield(hits.toList().map { it.path("_source") as ObjectNode })
        if (hits.size()<512) break
        val next = hits.last().path("sort")
        if (!next.isArray || next == previous) throw unavailable()
        query["search_after"] = next
        previous = next
    }
}

private fun auditQuery(ids: List<String>?, model: String?, endpoint: String?, status: Int?, dates: Map<String,Any>,
                       descending: Boolean, limit: Int): Map<String,Any?> {
    val filters = mutableListOf(dates)
    if (ids != null) filters += mapOf("terms" to mapOf("requestId" to ids))
    for ((field,value) in listOf("publicModel" to model,"endpointId" to endpoint,"httpStatus" to status)) {
        if (value != null) filters += mapOf("term" to mapOf(field to value))
    }
    val sort = mapOf("timestamp" to mapOf("order" to if (descending) "desc" else "asc",
        "numeric_type" to "date_nanos","format" to "strict_date_optional_time_nanos","unmapped_type" to "date_nanos"))
    val order = listOf(sort) + listOf("requestId","attemptId","service","event","upstreamResponseId","collectorId").map {
        mapOf(it to mapOf("order" to "asc","unmapped_type" to "keyword"))
    }
    return mapOf("size" to limit,"track_total_hits" to false,"query" to mapOf("bool" to mapOf("filter" to filters)),"sort" to order)
}
