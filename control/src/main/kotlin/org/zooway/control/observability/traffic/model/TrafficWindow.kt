package org.zooway.control.observability.traffic.model

import org.zooway.common.i18n.uiText
import java.time.Duration
import java.time.Instant

internal class TrafficWindow(val from: Instant, val to: Instant) {
    private val elapsed = Duration.between(from, to)
    // A partial last second still contributes a bucket. QPS uses the exact elapsed interval.
    val seconds = elapsed.seconds.toInt() + if (elapsed.nano == 0) 0 else 1
    val step = when {
        seconds <= 900 -> 60
        seconds <= 3600 -> 300
        seconds <= 21600 -> 900
        seconds <= 86400 -> 3600
        seconds <= 604800 -> 21600
        else -> 86400
    }

    fun response(source: String, totals: Map<Int, Long>, buckets: List<Map<Int, Long>>, quantiles: List<Long?>, ttft: Long?): Map<String, Any> {
        val total = totals.values.sum()
        val known = total - (totals[0] ?: 0)
        val ok = totals.groupCount(2)
        val summary = mapOf("totalRequests" to total, "count2xx" to ok, "count4xx" to totals.groupCount(4),
            "count5xx" to totals.groupCount(5), "unknownStatus" to total - known, "successRate" to if (known > 0) ok.toDouble()/known else -1.0,
            "p50Ms" to (quantiles[0] ?: -1L), "p95Ms" to (quantiles[1] ?: -1L), "p99Ms" to (quantiles[2] ?: -1L),
            "avgTtftMs" to (ttft ?: -1L), "qpsAvg" to total.toDouble() / (elapsed.toNanos() / 1_000_000_000.0))
        val series = buckets.mapIndexed { index, row ->
            mapOf("at" to from.plusSeconds(index.toLong()*step), "total" to row.values.sum(), "s2xx" to row.groupCount(2),
                "s4xx" to row.groupCount(4), "s5xx" to row.groupCount(5))
        }
        val breakdown = totals.toSortedMap().filterValues { it > 0 }.map { (status, count) ->
            mapOf("code" to if (status == 0) "未知" else status.toString(), "group" to if (status == 0) null else "${status / 100}xx",
                "label" to if (status == 0) uiText("traffic.noStatus") else "HTTP $status", "count" to count, "share" to 100.0*count/total)
        }
        return mapOf("source" to source, "from" to from, "to" to to, "summary" to summary, "timeSeries" to series, "statusBreakdown" to breakdown)
    }

    private fun Map<Int, Long>.groupCount(group: Int) = entries.sumOf { (code, count) -> if (code / 100 == group) count else 0L }
}
