package org.zooway.control.observability.external

import org.zooway.control.observability.external.http.ObservationHttpClient
import org.zooway.control.observability.traffic.model.TrafficWindow
import org.zooway.control.observability.unavailable
import java.net.URLEncoder
import kotlin.math.roundToLong
import org.springframework.core.env.Environment
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

internal class PrometheusTrafficMetricsQuery(env: Environment, mapper: ObjectMapper) {
    private val http = ObservationHttpClient(env, mapper, "prometheus", "Bearer")

    private fun query(path: String, params: Map<String, String>): JsonNode {
        val form = params.entries.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, Charsets.UTF_8)}" }
        val reply = http.call("POST", "/api/v1/$path", form.toByteArray(Charsets.UTF_8), "application/x-www-form-urlencoded")
        if (reply.path("status").asString() != "success" || !reply.path("data").path("result").isArray) throw unavailable()
        return reply.path("data").path("result")
    }

    fun overview(w: TrafficWindow): Map<String, Any> {
        val at = (w.to.toEpochMilli()/1000.0).toString()
        fun instant(expression: String) = query("query", mapOf("query" to expression, "time" to at))
        fun rounded(sample: JsonNode, factor: Int = 1) =
            sample.path(1).asString("").toDoubleOrNull()?.takeIf(Double::isFinite)?.let { (it*factor).roundToLong() }
        fun counts(seconds: Int) = "sum by (status) (increase(zooway_request_duration_seconds_count[${seconds}s]))"
        val totals = instant(counts(w.seconds)).associate { row ->
            row.path("metric").path("status").asInt() to (rounded(row.path("value")) ?: 0L)
        }
        val queryFrom = w.from.plusSeconds(w.step.toLong()).toEpochMilli()
        val rows = query("query_range", mapOf("query" to counts(w.step), "start" to (queryFrom/1000.0).toString(),
            "end" to at, "step" to w.step.toString()))
        val series = List(w.seconds/w.step) { mutableMapOf<Int, Long>() }
        for (row in rows) {
            val status = row.path("metric").path("status").asInt()
            for (sample in row.path("values")) {
                val i = ((sample.path(0).asDouble()*1000).roundToLong() - queryFrom)/(w.step*1000L)
                if (i in 0L until series.size) series[i.toInt()][status] = rounded(sample) ?: 0L
            }
        }
        val window = "[${w.seconds}s]"
        fun scalar(expression: String) = instant(expression).firstOrNull()?.path("value")?.let { rounded(it, 1000) }
        val quantiles = listOf(0.5,0.95,0.99).map { scalar("histogram_quantile($it,sum by(le)(rate(zooway_request_duration_seconds_bucket$window)))") }
        val ttft = scalar("sum(rate(zooway_model_ttft_seconds_sum$window))/sum(rate(zooway_model_ttft_seconds_count$window))")
        return w.response("prometheus", totals, series, quantiles, ttft)
    }
}
