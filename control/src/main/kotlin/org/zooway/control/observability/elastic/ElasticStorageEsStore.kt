package org.zooway.control.observability.elastic

import org.zooway.control.config.DeploymentTime
import org.zooway.control.config.InferenceRetention
import org.zooway.control.http.ControlProblem
import org.zooway.control.observability.external.http.ObservationHttpClient
import org.zooway.control.observability.unavailable
import java.time.Instant
import java.time.LocalDate
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.JsonNode

internal class ElasticStorageEsStore(private val pull: Boolean) {
    private data class PhysicalIndex(val family: String, val day: LocalDate?, val name: String, val primaryShards: Int,
                                     val replicas: Int, val docs: Long, val primaryBytes: Long, val totalBytes: Long)

    fun inventory(indices: ElasticIndices): Map<String,Any> {
        val physical = listIndices(indices)
        val today = LocalDate.now(DeploymentTime.zone)
        val audit = physical.filter { it.family == "audit" }.map { it.name }
        val needsProgress = if (pull) audit.toSet() else matchingIndices(indices, audit, indices.unprojectedAuditFilter())
        val pending = if (needsProgress.isNotEmpty())
            indices.progress.positions(indices.pattern("audit"), ElasticShardProgress.AUDIT).groupBy { it.shard.index }
        else emptyMap()
        val mixed = matchingIndices(indices, physical.filter { it.family == "inference" }.map { it.name },
            mapOf("terms" to mapOf("event" to listOf("archive_manifest", "archive_piece"))))
        val rows = physical.map { row ->
            val checkpoints = pending[row.name].orEmpty()
            val reason = when {
                row.day == null -> "STORAGE_FIXED_INDEX"
                row.day >= today -> "STORAGE_DAY_ACTIVE"
                row.name in mixed -> "STORAGE_LEGACY_MIXED_INDEX"
                row.name in needsProgress && (checkpoints.size != row.primaryShards ||
                    checkpoints.any { it.through < it.shard.last }) -> "STORAGE_AUDIT_PENDING"
                else -> ""
            }
            mapOf("family" to row.family, "day" to row.day?.toString().orEmpty(), "name" to row.name,
                "primaryShards" to row.primaryShards, "totalShards" to row.primaryShards * (1 + row.replicas),
                "documents" to row.docs, "primaryBytes" to row.primaryBytes, "totalBytes" to row.totalBytes,
                "canClean" to reason.isEmpty(), "blockedBy" to reason)
        }
        return mapOf("enabled" to true, "indices" to rows, "disk" to disk(indices.http))
    }

    fun expire(target: ElasticLogs, now: Instant, history: InferenceRetention) {
        target.customerRateCursor() // migrate any legacy cursor before retiring its old fixed index
        target.indices.expire("customer-rates", DeploymentTime.startOfDay(now, 2))
        for (family in listOf("audit", "requests")) target.indices.expire(family, DeploymentTime.startOfDay(now, 29), checkAudit = pull)
        target.indices.expire("inference", now.minus(history.retention), migratePendingBodies = history.enabled)
        target.indices.expire("archive", now.minus(history.retention))
    }

    fun clean(target: ElasticIndices, family: String, day: LocalDate?, before: LocalDate?, cutoff: Instant): Map<String,Any> {
        val removed = mutableListOf<Map<String,Any>>()
        var bytes = 0L
        try {
            val candidates = listIndices(target, family).filter { it.day != null && (it.day == day || before != null && it.day < before) }
            for (index in candidates) {
                val released = target.retire(index.name,family,cutoff,pull,manual = true) ?: continue
                bytes += released
                removed += mapOf("name" to index.name, "day" to index.day.toString(), "bytes" to released)
            }
        } catch (failure: Exception) {
            val problem = failure as? ControlProblem ?: ControlProblem(HttpStatus.SERVICE_UNAVAILABLE,
                "STORAGE_CLEANUP_INTERRUPTED","family","Elasticsearch could not confirm cleanup",failure)
            problem.body.setProperty("objects", removed)
            problem.body.setProperty("releasedBytes", bytes)
            throw problem
        }
        return mapOf("objects" to removed, "releasedBytes" to bytes)
    }

    private fun listIndices(indices: ElasticIndices, only: String? = null): List<PhysicalIndex> {
        val families = only?.let(::listOf) ?: indices.families
        val pattern = "${indices.prefix}-${only.orEmpty()}*"
        val rows = indices.http.json("GET", "/_cat/indices/$pattern?format=json&bytes=b&expand_wildcards=open" +
            "&h=index,pri,rep,docs.count,pri.store.size,store.size")
        return rows.mapNotNull { row ->
            val name = row.path("index").asString()
            val family = families.firstOrNull { name == "${indices.prefix}-$it" || name.startsWith("${indices.prefix}-$it-") }
                ?: return@mapNotNull null
            val base = "${indices.prefix}-$family"
            val date = if (name == base) null else runCatching { LocalDate.parse(name.removePrefix("$base-")) }.getOrNull()
                ?: return@mapNotNull null
            PhysicalIndex(family,date,name,row.path("pri").asInt(),row.path("rep").asInt(),row.path("docs.count").asLong(-1),
                row.path("pri.store.size").asLong(-1),row.path("store.size").asLong(-1))
        }.sortedBy { it.name }
    }

    private fun matchingIndices(indices: ElasticIndices, names: List<String>, filter: Map<String,Any>): Set<String> = buildSet {
        for (group in names.chunked(64)) {
            val query = mapOf("size" to 0, "query" to filter, "aggs" to
                mapOf("matching" to mapOf("terms" to mapOf("field" to "_index", "size" to group.size))))
            indices.search(group.joinToString(","), query).path("aggregations").path("matching").path("buckets")
                .forEach { add(it.path("key").asString()) }
        }
    }

    private fun disk(http: ObservationHttpClient): Map<String,Any> {
        try {
            val nodes = http.json("GET", "/_nodes/stats/fs?filter_path=_nodes.failed,nodes.*.name,nodes.*.roles,nodes.*.fs.total.available_in_bytes")
            if (nodes.path("_nodes").path("failed").asInt() != 0) throw unavailable()
            val free = nodes.path("nodes").properties().map { (id,node) ->
                mapOf("node" to id, "name" to node.path("name").asString(), "roles" to node.path("roles").toList().map(JsonNode::asString),
                    "availableDiskBytes" to node.path("fs").path("total").path("available_in_bytes").asLong(-1))
            }
            val settings = http.json("GET", "/_cluster/settings?include_defaults=true&flat_settings=true")
            fun effective(key: String) = listOf("transient","persistent","defaults").firstNotNullOfOrNull { layer ->
                settings.path(layer).get("cluster.routing.allocation.disk.watermark.$key")?.asString()
            }.orEmpty()
            val dataNodes = free.filter { row -> (row["roles"] as List<*>).any { it == "data" || it.toString().startsWith("data_") } }
            val available = dataNodes.map { it.getValue("availableDiskBytes") as Long }
            val total = if (available.isEmpty() || available.any { it < 0 }) -1L else available.sum()
            return mapOf("diskProbeStatus" to if (total < 0) "unavailable" else "available", "availableDiskBytes" to total, "nodes" to free,
                "highWatermark" to effective("high"), "highMaxHeadroom" to effective("high.max_headroom"))
        } catch (_: ResponseStatusException) {
            return mapOf("diskProbeStatus" to "unavailable","availableDiskBytes" to -1L)
        }
    }
}
