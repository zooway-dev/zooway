package org.zooway.control.observability.elastic

import org.zooway.control.observability.auditCounters
import org.zooway.control.observability.auditFields
import org.zooway.control.observability.traceHttpFields
import org.zooway.control.observability.unavailable
import tools.jackson.databind.node.ObjectNode

/** Refresh after observing a contiguous checkpoint: the following search can see every operation through it. */
internal class ElasticProjection(private val indices: ElasticIndices) {
    fun poll(pattern: String = indices.pattern("audit"), accept: (List<ObjectNode>) -> Unit) {
        val fields = auditFields + traceHttpFields + auditCounters.map { "reconciliation.$it" } + listOf("ttftMs", "reason", "reconciliation.status")
        consume(pattern, ElasticShardProgress.AUDIT, indices.unprojectedAuditFilter(), fields, 256, Int.MAX_VALUE, accept)
    }

    /** Backlogged original pieces are up to 192 KiB plus their SSE delta. Bound both the response and each polling pass. */
    fun pendingBodies(accept: (List<ObjectNode>) -> Unit): Boolean {
        val fields = listOf("schemaVersion", "service", "requestId", "attemptId", "teamId", "userId", "keyId", "startedAt", "timestamp",
            "api", "event", "kind", "contentType", "filename", "frame", "eventIndex", "piece", "complete", "body", "output",
            "archiveId", "capturedAt", "archivedAt")
        return consume("${indices.prefix}-inference", ElasticShardProgress.PENDING_BODIES,
            mapOf("term" to mapOf("collectorState" to "pending")), fields, 12, 8, accept)
    }

    private fun consume(pattern: String, job: String, filter: Map<String, Any>, fields: List<String>, size: Int, pages: Int,
                        accept: (List<ObjectNode>) -> Unit): Boolean {
        indices.prepare()
        val pending = indices.progress.positions(pattern, job).filter { it.through < it.shard.contiguous }
        if (pending.isEmpty()) return false
        for (batch in pending.map { it.shard.index }.distinct().chunked(30)) {
            val reply = indices.http.json("POST", "/${batch.joinToString(",")}/_refresh?ignore_unavailable=true")
            if (reply.path("_shards").path("failed").asInt() != 0) throw unavailable()
        }
        var more = false
        var failed: Exception? = null
        for (position in pending) {
            try {
                if (consumeShard(position, job, filter, fields, size, pages, accept)) more = true
            } catch (e: Exception) {
                if (job != ElasticShardProgress.PENDING_BODIES) throw e
                val shard = position.shard
                failed = IllegalStateException("${shard.index} shard=${shard.number} after=${position.through}: ${e.message}", e)
            }
        }
        if (failed != null) throw failed
        return more
    }

    private fun consumeShard(position: ElasticShardProgress.Position, job: String, filter: Map<String, Any>,
                             fields: List<String>, size: Int, pages: Int, accept: (List<ObjectNode>) -> Unit): Boolean {
        val shard = position.shard
        var after = position.through
        var read = 0
        while (after < shard.contiguous && read++ < pages) {
            val bounds = mapOf("range" to mapOf("_seq_no" to mapOf("gt" to after, "lte" to shard.contiguous)))
            val query = mapOf("size" to size, "sort" to listOf("_seq_no"), "track_total_hits" to false, "_source" to fields,
                "query" to mapOf("bool" to mapOf("filter" to listOf(filter, bounds))))
            val hits = indices.search(shard.index, query, "&preference=_shards:${shard.number}").path("hits").path("hits")
            if (!hits.isEmpty) accept(hits.toList().map { it.path("_source") as ObjectNode })
            after = if (hits.size() < size) shard.contiguous else hits.last().path("sort")[0].longValue()
            indices.progress.confirm(shard, job, after)
        }
        return after < shard.contiguous
    }
}
