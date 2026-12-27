package org.zooway.control.observability.analytics

import org.zooway.control.http.HistoryWindow
import org.zooway.control.http.badInput
import org.zooway.control.observability.traffic.model.TrafficWindow
import java.math.BigDecimal
import java.time.Instant

internal fun trafficWindow(range: String, to: Instant, absolute: HistoryWindow?): TrafficWindow {
    if (absolute != null) return TrafficWindow(absolute.from, absolute.to)
    val seconds = when (range) {
        "15m" -> 900L
        "1h" -> 3600L
        "6h" -> 21600L
        "24h" -> 86400L
        "7d" -> 604800L
        else -> badInput("Unknown analytics range")
    }
    return TrafficWindow(to.minusSeconds(seconds), to)
}

private typealias TrafficRow = Map<String, Any?>

internal class TrafficBreakdown(private val window: TrafficWindow, private val groups: Map<String, List<TrafficRow>>) {
    private val bucketCount = (window.seconds + window.step - 1) / window.step
    private val total = groups.getValue("total").single()

    private fun rows(name: String) = groups[name].orEmpty()
    private fun TrafficRow.count(key: String) = this[key] as Long
    private fun TrafficRow.tokensM() = (this["tokens"] as BigDecimal?)?.movePointLeft(6)
    private fun statusCounts(rows: List<TrafficRow>) = rows.associate { (it["status"] as Int? ?: 0) to it.count("requests") }

    fun overview(): Map<String, Any> {
        val buckets = rows("bucketStatus").groupBy { it["bucket"] }
        return window.response("gateway-audit", statusCounts(rows("status")),
            List(bucketCount) { statusCounts(buckets[it].orEmpty()) },
            listOf("p50", "p95", "p99").map { total[it] as Long? }, total["ttft"] as Long?)
    }

    fun withDetails(base: Map<String, Any>, slow: List<TrafficRow>, admin: Boolean, switches: Map<String, Long>,
                    endpoint: String?): Map<String, Any> {
        val inputs = (total["inputs"] as BigDecimal?)?.toDouble()
        val hitRate = if (inputs == null || inputs == 0.0) -1.0 else (total["hits"] as BigDecimal).toDouble() / inputs
        val summary = base.getValue("summary") as Map<*, *>
        val buckets = rows("bucket").associateBy { it["bucket"] }
        val timeSeries = (base.getValue("timeSeries") as List<*>).mapIndexed { i, row ->
            (row as Map<*, *>) + ("tokensM" to (buckets[i]?.tokensM() ?: -1))
        }
        val modelBuckets = rows("modelBucket").filter { it["model"] != null }.groupBy { it["model"] as String }
        val errorBuckets = rows("modelStatusBucket").filter { it["model"] != null && unusual(it) }
            .groupBy { "${it["model"]} · ${it["status"]}" }
        val keys = dimensions("key", "key_id").map {
            metrics(it) + mapOf("id" to it["key_id"], "name" to it["name"], "prefix" to it["prefix"]) +
                if (admin) mapOf("teamId" to it["team"], "team" to it["team_name"],
                    "diagnosticTeam" to it["diagnostic_team"], "ownerUser" to it["login"]) else emptyMap()
        }
        val result = base + mapOf("summary" to summary + usage(total) + mapOf("totalTokens" to (total["tokens"] ?: -1), "cacheHitRate" to hitRate),
            "timeSeries" to timeSeries, "slowRequests" to slow, "byKey" to keys,
            "byModel" to dimensions("model", "model").map { metrics(it) + ((if (admin) "id" else "publicModel") to it["model"]) },
            "modelTtftSeries" to series(modelBuckets) { it?.get("ttft") as Long? },
            "modelTokenSeries" to series(modelBuckets) { it?.tokensM() },
            "non200ByModelSeries" to series(errorBuckets) { it?.count("requests") ?: 0L })
        if (!admin) return result
        val finalEndpoints = dimensions("endpoint", "endpoint").associateBy { it["endpoint"] as String }
        val allEndpoints = finalEndpoints.keys + switches.keys.filter { endpoint == null || endpoint == it }
        val endpoints = allEndpoints.map { id ->
            val row = finalEndpoints[id]
            val data = if (row != null) metrics(row) else mapOf("requests" to 0L, "s4xx" to 0L, "s5xx" to 0L)
            data + mapOf("id" to id, "provider" to row?.get("provider"), "failoverOut" to (switches[id] ?: 0L))
        }
        val counts = keys.associate { it["id"] to it.count("requests") }
        val errors = dimensions("keyStatus", "key_id").filter(::unusual).map {
            mapOf("keyId" to it["key_id"], "keyName" to it["name"], "prefix" to it["prefix"], "team" to it["team_name"],
                "diagnosticTeam" to it["diagnostic_team"],
                "status" to it["status"].toString(), "count" to it["requests"], "lastSeen" to it["latest"],
                "sharePct" to 100.0 * it.count("requests") / counts.getValue(it["key_id"]))
        }
        return result + mapOf("byEndpoint" to endpoints, "keyStatusMatrix" to errors)
    }

    private fun unusual(row: TrafficRow) = row["status"] != null && row["status"] != 200

    private fun dimensions(kind: String, field: String) = rows(kind).filter { it[field] != null }
        .sortedWith(compareByDescending<TrafficRow> { it.count("requests") }.thenBy { it[field] as String })

    private fun usage(row: TrafficRow) = mapOf("knownUsageRequests" to row["measured"],
        "unknownUsageRequests" to row.count("requests") - row.count("measured"))

    private fun metrics(row: TrafficRow): TrafficRow {
        val known = row.count("known")
        return mapOf("requests" to row["requests"], "s4xx" to row["s4xx"], "s5xx" to row["s5xx"],
            "successRate" to if (known > 0) row.count("s2xx").toDouble() / known else -1.0,
            "p95Ms" to (row["p95"] ?: -1L), "ttftMs" to (row["ttft"] ?: -1L), "tokens" to (row["tokens"] ?: -1)) + usage(row)
    }

    private fun series(groups: Map<String, List<TrafficRow>>, value: (TrafficRow?) -> Number?) =
        groups.toSortedMap().map { (label, rows) ->
            val buckets = rows.associateBy { it["bucket"] as Int }
            mapOf("key" to label, "label" to label, "values" to List(bucketCount) { value(buckets[it]) ?: -1 })
        }
}
