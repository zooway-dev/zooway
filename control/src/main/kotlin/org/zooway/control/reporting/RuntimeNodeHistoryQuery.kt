package org.zooway.control.reporting

import org.zooway.control.config.DeploymentTime
import org.zooway.control.maintenance.ReportingDatabase
import org.zooway.control.http.badInput
import org.zooway.control.observability.nodes.NODE_SAMPLE_RETENTION
import org.zooway.control.observability.nodes.LATEST_NODE_SAMPLES
import java.net.URI
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.UUID
import org.springframework.core.env.Environment
import org.springframework.jdbc.core.RowCallbackHandler
import org.springframework.stereotype.Service
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

@Service
internal class RuntimeNodeHistoryQuery(private val reporting: ReportingDatabase, private val mapper: ObjectMapper, env: Environment) {
    private val db = reporting.jdbc
    private val retention = NODE_SAMPLE_RETENTION
    private val liveWindow = Duration.ofMinutes(30)
    private val grafana = env.getProperty("CONTROL_GRAFANA_URL").orEmpty().takeIf { configured ->
        val uri = runCatching { URI.create(configured) }.getOrNull()
        uri != null && uri.scheme in setOf("http","https") && uri.host != null && uri.userInfo == null
    }
    private val zone = DeploymentTime.zone
    private val clockFormat = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss XXX").withZone(zone)

    fun overview(now: Instant = Instant.now(), from: Instant? = null, to: Instant? = null): Map<String,Any?> = reporting.snapshot {
        if ((from == null) != (to == null)) badInput("Supply both from and to for node history")
        val first = maxOf(from ?: now.minus(retention), now.minus(retention))
        val last = to ?: now.plusSeconds(45)
        if (last <= first || last > now.plusSeconds(45)) badInput("Invalid node history range")
        val asOf = minOf(last, now)
        val lower = Timestamp.from(first)
        val upper = Timestamp.from(last)
        val rows = latestSamples(lower, upper, asOf)
        val peaks = from != null && Duration.between(first, last) > liveWindow
        fillSeries(rows, lower, upper, latestOnly = from == null, peaks = peaks)
        val nodes = rows.values.sortedWith(compareBy<ObjectNode> { it.path("status").asString() == "offline" }
            .thenBy { it.path("instance").asString() }.thenByDescending { Instant.parse(it.path("sampledAt").asString()) })
        val live = nodes.filter { it.path("status").asString() == "healthy" }
        val mode = when {
            live.size == 1 && live.single().path("modules").size() == 3 -> "embedded"
            live.any { it.path("modules").size() > 1 } -> "hybrid"
            else -> "multi-pod"
        }
        mapOf("nodes" to nodes,"deployMode" to mode,"telemetryMode" to "postgres","metricsPath" to "/internal/metrics",
            "from" to first, "to" to last, "statusAsOf" to asOf, "retentionHours" to retention.toHours(), "timeZone" to zone.id,
            "seriesMode" to when { from == null -> "latest-30m"; peaks -> "peak-15m"; else -> "raw" },
            "prometheusExposed" to live.takeIf { it.isNotEmpty() }?.all { it.path("prometheusExposed").asBoolean(false) },
            "grafanaUrl" to grafana)
    }

    private fun latestSamples(lower: Timestamp, upper: Timestamp, asOf: Instant): Map<UUID,ObjectNode> =
        db.query("""SELECT boot_id,sampled_at,data::text FROM ($LATEST_NODE_SAMPLES) latest
            ORDER BY boot_id,sampled_at,module""", { row, _ ->
            val id = row.getObject(1, UUID::class.java)
            val at = row.getTimestamp(2).toInstant()
            val node = mapper.readTree(row.getString(3)) as ObjectNode
            val onlineUntil = node.get("onlineUntil")?.asString()?.let(Instant::parse) ?: at.plusSeconds(45)
            node.remove("onlineUntil")
            node.put("bootId",id.toString()).put("sampledAt",at.toString())
                .put("status",if (onlineUntil < asOf) "offline" else "healthy")
            val uptime = Duration.ofMillis(node.path("uptimeMs").asLong(0))
            node.put("uptime","${uptime.toDays()}d ${uptime.toHoursPart()}h ${uptime.toMinutesPart()}m")
            node.putArray("series")
            id to node
        }, lower,upper).toMap()

    private fun fillSeries(rows: Map<UUID,ObjectNode>, lower: Timestamp, upper: Timestamp, latestOnly: Boolean, peaks: Boolean) {
        if (rows.isEmpty()) return
        // An offline JVM's default chart ends at its own last sample. Do one indexed time-range lookup per JVM.
        val lookup = if (latestOnly) """unnest(?::uuid[],?::text[],?::timestamptz[]) AS n(id,service,last_at)
            CROSS JOIN LATERAL (SELECT sampled_at,boot_id,data FROM runtime_node_sample
              WHERE boot_id=n.id AND module=n.service AND NOT deleted
                AND sampled_at BETWEEN greatest(?,n.last_at - interval '30 minutes') AND n.last_at
              ORDER BY sampled_at) s""" else "runtime_node_sample WHERE NOT deleted AND sampled_at BETWEEN ? AND ?"
        val args: Array<Any> = if (latestOnly) arrayOf(rows.keys.toTypedArray(), rows.values.map { it.path("modules").path(0).asString() }.toTypedArray(),
            rows.values.map { it.path("sampledAt").asString() }.toTypedArray(), lower) else arrayOf(lower, upper)
        val at = if (peaks) "date_bin(interval '15 minutes',sampled_at,timestamptz 'epoch')" else "sampled_at"
        val group = if (peaks) "GROUP BY 1,2" else ""
        val sql = "SELECT boot_id,$at,jsonb_build_object(${seriesFields(peaks)})::text FROM $lookup $group ORDER BY 2,1"
        db.query(sql, RowCallbackHandler { row ->
            val node = rows.getValue(row.getObject(1,UUID::class.java))
            val point = mapper.readTree(row.getString(3)) as ObjectNode
            val at = row.getTimestamp(2).toInstant()
            point.put("t",clockFormat.format(at)).put("sampledAt",at.toString())
            node.withArrayProperty("series").add(point)
            val eventLoop = node.path("netty").path("eventLoop") as? ObjectNode
            val pending = point.path("pendingTasks")
            if (eventLoop != null && pending.isNumber && pending.asLong() > eventLoop.path("maxPendingTasks").asLong(-1)) {
                eventLoop.put("maxPendingTasks",pending.asLong())
            }
        }, *args)
    }

    private fun seriesFields(peaks: Boolean) = seriesPaths.entries.joinToString(",") { (name, path) ->
        val field = if (peaks) "max(CASE WHEN jsonb_typeof(data#>'$path')='number' THEN (data#>>'$path')::numeric END)"
            else "data#>'$path'"
        "'$name',$field"
    }

    private companion object {
        val seriesPaths = mapOf("cpu" to "{hostMetrics,cpuPct}", "mem" to "{hostMetrics,memPct}",
            "netIn" to "{hostMetrics,netInMbps}", "netOut" to "{hostMetrics,netOutMbps}", "heapMb" to "{jvm,heapUsedMb}",
            "directMb" to "{jvm,offHeap,direct,usedMb}", "pendingTasks" to "{netty,eventLoop,pendingTasks}")
    }
}
