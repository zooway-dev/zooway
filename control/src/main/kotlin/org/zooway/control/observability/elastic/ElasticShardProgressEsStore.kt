package org.zooway.control.observability.elastic

import org.zooway.control.observability.external.http.ObservationHttpClient
import org.zooway.control.observability.unavailable
import tools.jackson.databind.ObjectMapper

/** Cursors belong to physical primaries. A deleted and recreated index has a different UUID. */
internal class ElasticShardProgress(private val http: ObservationHttpClient, private val mapper: ObjectMapper, private val state: String) {
    data class Shard(val index: String, val uuid: String, val number: Int, val contiguous: Long, val last: Long) {
        fun id(job: String) = "$job-$uuid-$number"
    }

    data class Position(val shard: Shard, val through: Long)

    fun positions(pattern: String, job: String): List<Position> {
        val fields = "_shards.failed,indices.*.uuid,indices.*.shards.*.routing.primary," +
            "indices.*.shards.*.seq_no.global_checkpoint,indices.*.shards.*.seq_no.max_seq_no"
        val path = "/$pattern/_stats/docs?level=shards&ignore_unavailable=true&allow_no_indices=true&filter_path=$fields"
        val stats = http.call("GET", path, null, allowMissing = true)
        if (stats.path("_shards").path("failed").asInt() != 0) throw unavailable()
        val shards = mutableListOf<Shard>()
        for ((name, index) in stats.path("indices").properties()) {
            for ((number, copies) in index.path("shards").properties()) {
                val primary = copies.firstOrNull { it.path("routing").path("primary").asBoolean() } ?: throw unavailable()
                val seq = primary.path("seq_no")
                if (!seq.has("global_checkpoint") || !seq.has("max_seq_no")) throw unavailable()
                shards += Shard(name, index.path("uuid").asString(), number.toInt(), seq.path("global_checkpoint").longValue(),
                    seq.path("max_seq_no").longValue())
            }
        }
        if (shards.isEmpty()) return emptyList()
        val stored = http.json("POST", "/$state/_mget", mapOf("ids" to shards.map { it.id(job) })).path("docs")
        if (stored.size() != shards.size || stored.any { it.has("error") }) throw unavailable()
        return shards.mapIndexed { i, shard -> Position(shard, stored[i].path("_source").path("through").asLong(-1)) }
    }

    fun confirm(shard: Shard, job: String, through: Long) {
        val path = "/$state/_doc/${shard.id(job)}?version=${through + 1}&version_type=external_gte"
        http.call("PUT", path, mapper.writeValueAsBytes(mapOf("through" to through)), allowStaleVersion = true)
    }

    fun caughtUp(index: String, job: String): Boolean {
        val topology = http.call("GET", "/$index/_settings/index.number_of_shards,index.uuid?flat_settings=true", null, allowMissing = true)
            .path(index).path("settings")
        val count = topology.path("index.number_of_shards").asInt()
        val expected = topology.path("index.uuid").asString("")
        val primary = positions(index, job)
        return count > 0 && primary.size == count && primary.all { (shard, through) ->
            shard.uuid == expected && through >= shard.last
        }
    }

    companion object {
        const val AUDIT = "pull"
        const val PENDING_BODIES = "legacy-inference"
    }
}
