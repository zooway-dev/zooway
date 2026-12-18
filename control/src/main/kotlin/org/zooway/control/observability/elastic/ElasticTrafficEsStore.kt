package org.zooway.control.observability.elastic

import org.zooway.control.observability.traffic.model.TrafficWindow
import kotlin.math.roundToLong
import tools.jackson.databind.JsonNode

internal fun ElasticLogs.overview(w: TrafficWindow, filters: Map<String, String>): Map<String, Any> {
    val target = targets.window("requests",w.from,w.to)
    val predicates = mutableListOf<Map<String, Any>>(mapOf("term" to mapOf("finished" to true)),
        targets.dates(target,"timestamp",w.from,w.to))
    for (name in listOf("teamId", "userId", "keyId", "publicModel", "endpointId", "businessId")) {
        filters[name]?.let { predicates += mapOf("term" to mapOf(name to it)) }
    }
    val byStatus = mapOf("terms" to mapOf("field" to "httpStatus", "missing" to 0, "size" to 600))
    val timeline = mapOf("date_histogram" to mapOf("field" to "timestamp", "fixed_interval" to "${w.step}s",
        "offset" to "${Math.floorMod(w.from.toEpochMilli(), w.step * 1000L)}ms"), "aggs" to mapOf("status" to byStatus))
    val aggs = indices.search(target, mapOf("size" to 0, "query" to mapOf("bool" to mapOf("filter" to predicates)), "aggs" to mapOf(
        "status" to byStatus, "timeline" to timeline, "ttft" to mapOf("avg" to mapOf("field" to "ttftMs")),
        "duration" to mapOf("percentiles" to mapOf("field" to "durationMs", "percents" to listOf(50,95,99)))))).path("aggregations")
    fun counts(node: JsonNode) = node.path("status").path("buckets").associate { it.path("key").asInt() to it.path("doc_count").asLong() }
    val rows = aggs.path("timeline").path("buckets").associateBy { it.path("key").asLong() }
    val series = List(w.seconds/w.step) { i -> rows[w.from.toEpochMilli() + i*w.step*1000L]?.let(::counts).orEmpty() }
    val percentiles = listOf("50.0","95.0","99.0").map { aggs.path("duration").path("values").path(it).rounded() }
    return w.response("elasticsearch", counts(aggs), series, percentiles, aggs.path("ttft").path("value").rounded())
}

private fun JsonNode.rounded(): Long? = takeIf { it.isNumber }?.doubleValue()?.takeIf(Double::isFinite)?.roundToLong()
