package org.zooway.control.observability.elastic

import org.zooway.control.config.ElasticShardSettings
import org.zooway.control.config.InferenceRetention
import org.zooway.control.observability.external.http.ObservationHttpClient
import org.zooway.control.observability.invalidReport
import org.zooway.control.observability.textValue
import org.zooway.control.observability.traffic.model.CustomerRatePoint
import org.zooway.control.observability.unavailable
import java.io.ByteArrayOutputStream
import java.time.Duration
import java.time.Instant
import java.util.Base64
import org.springframework.core.env.Environment
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

internal fun openElasticLogs(env: Environment, mapper: ObjectMapper, history: InferenceRetention): ElasticLogs {
    val http = ObservationHttpClient(env, mapper, "elasticsearch", "ApiKey")
    return ElasticLogs(http, mapper, env.getProperty("control.elasticsearch.index-prefix", "zooway"), history.retention,
        history.keywordSearch && history.enabled, env.getProperty("control.elasticsearch.text-analyzer", "standard"),
        ElasticShardSettings(env))
}

internal class ElasticLogs(private val http: ObservationHttpClient, private val mapper: ObjectMapper, prefix: String,
                          retention: Duration = Duration.ofDays(30), val keywordSearch: Boolean = true, analyzer: String = "standard",
                          shards: ElasticShardSettings = ElasticShardSettings()) {
    val indices = ElasticIndices(http, mapper, prefix, retention, keywordSearch, analyzer, shards)
    val targets = ElasticSearchTargets(indices)
    private data class Write(val operation: String, val index: String, val id: String, val document: Any, val version: Long? = null)
    @Volatile private var legacySummariesPossible = true

    fun identity(fields: List<Any?>): String = indices.identity(fields)

    fun multiSearch(target: String, queries: List<Map<String, Any?>>): List<JsonNode> {
        return queries.chunked(32).flatMap { group ->
            val bytes = ByteArrayOutputStream()
            for (query in group) {
                bytes.write("{}\n".toByteArray())
                bytes.write(mapper.writeValueAsBytes(query))
                bytes.write(10)
            }
            val reply = http.call("POST", "/$target/_msearch?ignore_unavailable=true&allow_no_indices=true",
                bytes.toByteArray(), "application/x-ndjson").path("responses")
            if (reply.size() != group.size || reply.any { it.has("error") || it.path("timed_out").asBoolean() ||
                it.path("_shards").path("failed").asInt() != 0 }) throw unavailable()
            reply.toList()
        }
    }

    fun storeTrace(events: List<ObjectNode>, collected: Boolean = false) {
        val writes = mutableListOf<Write>()
        val summaries = mutableListOf<Pair<String, ObjectNode>>()
        val legacyDates = mutableMapOf<String,String>()
        for (event in events) {
            val kind = event.textValue("event")
            val request = event.textValue("requestId")
            val attempt = event.textValue("attemptId")
            val at = event.textValue("timestamp")
            if (!collected) {
                val key = if (request == null) identity(listOf(event)) else identity(listOf(event.textValue("service"), kind,
                    request, attempt, event.textValue("upstreamResponseId")))
                // The producer retains this push until the same Control transaction commits the PG summary.
                writes += Write("create", indices.eventIndex("audit", event, legacyDates), key,
                    event.deepCopy().put("collectorId", key).put("controlPushed", true))
            }
            if (request == null || attempt == null) continue
            val doc = mapper.createObjectNode().put("requestId", request).put("attemptId", attempt).put("seenAt", at)
            when (kind) {
                "gateway_request_finished" -> {
                    if (event.textValue("api") == "unmatched") continue
                    doc.put("finished", true)
                    copy(event, doc, "timestamp","httpStatus","durationMs","api","teamId","userId","keyId","publicModel")
                }
                "gateway_route_selected" -> copy(event, doc, "businessId","endpointId","publicModel")
                "upstream_attempt_finished" -> copy(event, doc, "ttftMs", "endpointId", "publicModel")
                else -> continue
            }
            summaries += indices.eventIndex("requests", event, legacyDates) to doc
        }
        appendSummaries(writes, summaries)
        bulk(writes, refresh = !collected)
    }

    private fun appendSummaries(writes: MutableList<Write>, summaries: List<Pair<String, ObjectNode>>) {
        for (group in summaries.chunked(128)) {
            val keys = group.map { (_, doc) -> doc.path("requestId").asString() to doc.path("attemptId").asString() }
            val existing = legacySummaries(keys)
            group.forEachIndexed { i, (daily, doc) ->
                val id = existing[keys[i]]
                if (id != null) writes += Write("update", "${indices.prefix}-requests", id, mapOf("doc" to doc))
                else writes += Write("update", daily, identity(listOf(keys[i].first, keys[i].second)),
                    mapOf("doc" to doc, "doc_as_upsert" to true))
            }
        }
    }

    /** A summary already included in fixed-index dashboards must remain a single document when its old audit is replayed. */
    private fun legacySummaries(keys: List<Pair<String, String>>): Map<Pair<String, String>, String> {
        if (!legacySummariesPossible) return emptyMap()
        val alternatives = keys.distinct().map { (request, attempt) ->
            mapOf("bool" to mapOf("filter" to listOf(mapOf("term" to mapOf("requestId" to request)),
                mapOf("term" to mapOf("attemptId" to attempt)))))
        }
        val query = mapOf("size" to alternatives.size, "_source" to listOf("requestId", "attemptId"),
            "query" to mapOf("bool" to mapOf("should" to alternatives, "minimum_should_match" to 1)))
        val response = http.call("POST", "/${indices.prefix}-requests/_search?allow_partial_search_results=false",
            mapper.writeValueAsBytes(query), allowMissing = true)
        if (response.isMissingNode) {
            legacySummariesPossible = false
            return emptyMap()
        }
        if (response.path("timed_out").asBoolean()) throw unavailable()
        return response.path("hits").path("hits").associate { hit ->
            val row = hit.path("_source")
            (row.path("requestId").asString() to row.path("attemptId").asString()) to hit.path("_id").asString()
        }
    }

    private fun copy(from: ObjectNode, to: ObjectNode, vararg names: String) {
        for (name in names) from.get(name)?.takeUnless { it.isNull }?.let { to.set(name, it) }
    }

    fun storeBodies(documents: Map<String, ObjectNode>, refresh: Boolean = true) {
        val legacyDates = mutableMapOf<String,String>()
        val rows = mutableListOf<Write>()
        val blocks = mutableMapOf<Pair<String,String>, MutableList<ObjectNode>>()
        for ((id, doc) in documents) {
            val family = if (doc.textValue("event") in archiveEvents) "archive" else "inference"
            val index = indices.eventIndex(family, doc, legacyDates)
            val standalone = doc.path("standalone").asBoolean(false)
            doc.remove("standalone")
            if (!standalone && packableSse(doc)) {
                val bucket = doc.path("eventIndex").longValue() / SSE_BLOCK_FRAMES
                val blockId = identity(listOf("sse-block",doc.textValue("requestId"),doc.textValue("attemptId"),bucket))
                blocks.getOrPut(index to blockId) { mutableListOf() }.add(doc)
            } else rows += Write("create", index, id, doc.put("collectorId", id))
        }
        for ((key, docs) in blocks) {
            val (index, id) = key
            val first = docs.first()
            val empty = mapOf("sseBlock" to true,"requestId" to first.textValue("requestId"),"attemptId" to first.textValue("attemptId"),
                "event" to "sse_chunk","service" to "protocol","piece" to 0,"complete" to true,"collectorId" to id,
                "eventIndex" to emptyList<Long>(),"frames" to emptyList<Any>())
            val script = mapOf("id" to "${indices.prefix}-sse-block","params" to mapOf("frames" to docs.map(::compactFrame)))
            rows += Write("update",index,id,mapOf("scripted_upsert" to true,"upsert" to empty,"script" to script))
        }
        val conflicts = bulk(rows, refresh).filter { (it.document as? ObjectNode)?.textValue("event") in archiveEvents }
        for ((index, sameDay) in conflicts.groupBy { it.index }) checkArchiveReplays(index, sameDay)
    }

    private fun checkArchiveReplays(index: String, rows: List<Write>) {
        val fields = listOf("teamId","userId","keyId","requestId","attemptId","archiveId","event","api","kind","frame",
            "contentType","filename","occurredMicros","piece","complete","bodySha256")
        val result = http.json("POST", "/$index/_mget?_source=${fields.joinToString(",")}", mapOf("ids" to rows.map { it.id }))
        val docs = result.path("docs")
        if (docs.size() != rows.size) throw unavailable()
        rows.forEachIndexed { i, row ->
            val saved = docs[i].path("_source")
            if (!saved.isObject) throw unavailable()
            val reported = row.document as ObjectNode
            if (fields.any { field -> !sameValue(saved.get(field), reported.get(field)) })
                invalidReport("Archive identity or piece conflict")
        }
    }

    private fun sameValue(a: JsonNode?, b: JsonNode?): Boolean {
        if (a?.isIntegralNumber == true && b?.isIntegralNumber == true) return a.bigIntegerValue() == b.bigIntegerValue()
        return a?.takeUnless { it.isNull } == b?.takeUnless { it.isNull }
    }

    fun readBodies(ids: List<String>, archives: Boolean = false): Map<String, JsonNode> {
        val result = mutableMapOf<String, JsonNode>()
        fun read(id: String, hit: JsonNode) {
            val body = hit.path("_source") as? ObjectNode ?: throw unavailable()
            if (hit.path("_id").asString() != id) throw unavailable()
            if (!body.path("body").isString) body.put("body", Base64.getEncoder().encodeToString(body.elasticBodyBytes()))
            result[id] = body
        }
        for (batch in ids.distinct().chunked(64)) {
            // Old PG locators refer to this fixed index. Prefer the original when a spool was replayed into a daily index.
            val docs = batch.map { id -> mapOf("_index" to "${indices.prefix}-inference", "_id" to id) }
            val fixed = http.json("POST", "/_mget?_source=body,output,utf8,logText,bodyTail,prefixBytes", mapOf("docs" to docs)).path("docs")
            if (fixed.size() != batch.size) throw unavailable()
            for ((i, hit) in fixed.withIndex()) {
                if (hit.has("error") && hit.path("error").path("type").asString() != "index_not_found_exception") throw unavailable()
                if (hit.path("found").asBoolean()) read(batch[i],hit)
            }
            val missing = batch.filterNot(result::containsKey)
            // A copy of A in two physical indices must never consume B's place in a bounded search result.
            val lookups = missing.map { id -> mapOf("size" to 1, "track_total_hits" to false, "_source" to listOf("body","output","utf8","logText","bodyTail","prefixBytes"),
                "sort" to listOf("_index"), "query" to mapOf("ids" to mapOf("values" to listOf(id)))) }
            val target = if (archives) indices.pattern("inference") + "," + indices.pattern("archive",false) else indices.pattern("inference")
            for ((i, reply) in multiSearch(target,lookups).withIndex()) {
                val hit = reply.path("hits").path("hits").firstOrNull() ?: throw unavailable()
                read(missing[i],hit)
            }
        }
        return result
    }

    fun customerRateCursor(): Long? {
        indices.prepareState()
        val doc = http.call("GET", "/${indices.state}/_doc/customer-rates", null, allowMissing = true)
        if (doc.path("found").asBoolean()) return doc.path("_source").path("nextBucket").longValue()
        val legacy = http.call("GET", "/${indices.prefix}-customer-rates/_doc/cursor", null, allowMissing = true)
        return legacy.path("_source").get("nextBucket")?.longValue()?.also(::advanceCustomerRates)
    }

    fun storeCustomerRates(points: List<CustomerRatePoint>) {
        for (chunk in points.chunked(256)) bulk(chunk.map { p ->
            val fields = mapOf("keyId" to p.keyId,"windowStart" to p.windowStart.toString(),"requests" to p.requests,
                "responses429" to p.responses429,"knownTokens" to p.knownTokens,"pendingTokenItems" to p.pendingTokenItems,
                "allocatedRequests" to p.allocatedRequests,"allocatedTokens" to p.allocatedTokens)
            Write("index",indices.name("customer-rates",p.windowStart),"${p.keyId}:${p.windowStart.epochSecond}",fields,p.readVersion)
        })
    }

    fun advanceCustomerRates(nextBucket: Long) {
        indices.prepareState()
        val path = "/${indices.state}/_doc/customer-rates?version=$nextBucket&version_type=external_gte"
        http.call("PUT", path, mapper.writeValueAsBytes(mapOf("nextBucket" to nextBucket)), allowStaleVersion = true)
    }

    fun pendingRateWindows(first: Long, end: Long, limit: Int): List<Long> {
        val bounds = mapOf("gte" to Instant.ofEpochSecond(first*10).toString(),"lt" to Instant.ofEpochSecond(end*10).toString())
        val filters = listOf(mapOf("range" to mapOf("windowStart" to bounds)),mapOf("range" to mapOf("pendingTokenItems" to mapOf("gt" to 0))))
        val query = mapOf("size" to 0,"query" to mapOf("bool" to mapOf("filter" to filters)),
            "aggs" to mapOf("windows" to mapOf("terms" to mapOf("field" to "windowStart","size" to limit,"order" to mapOf("_key" to "asc")))))
        val target = targets.window("customer-rates", Instant.ofEpochSecond(first*10), Instant.ofEpochSecond(end*10), "windowStart")
        return indices.search(target, query).path("aggregations").path("windows").path("buckets").toList()
            .map { it.path("key").longValue() / 10_000 }
    }


    private fun bulk(writes: List<Write>, refresh: Boolean = false): List<Write> {
        if (writes.isEmpty()) return emptyList()
        indices.prepare()
        val data = ByteArrayOutputStream()
        for (row in writes) {
            val meta = mutableMapOf<String, Any>("_index" to row.index, "_id" to row.id)
            if (row.operation == "update") meta["retry_on_conflict"] = 4
            if (row.version != null) {
                meta["version"] = row.version
                meta["version_type"] = "external_gte"
            }
            data.write(mapper.writeValueAsBytes(mapOf(row.operation to meta)))
            data.write(10)
            data.write(mapper.writeValueAsBytes(row.document))
            data.write(10)
        }
        val visibility = if (refresh) "&refresh=wait_for" else ""
        val result = http.call("POST", "/_bulk?filter_path=errors,items.*.status$visibility", data.toByteArray(), "application/x-ndjson")
        val items = result.path("items")
        if (!items.isArray || items.size() != writes.size) throw unavailable()
        val conflicts = mutableListOf<Write>()
        for ((index, row) in writes.withIndex()) {
            val status = items[index].path(row.operation).path("status").asInt()
            if (status == 409 && row.operation == "create") conflicts += row
            if (status !in 200..299 && !(status == 409 && (row.operation == "create" || row.version != null))) throw unavailable()
        }
        return conflicts
    }


    private companion object {
        val archiveEvents = setOf("archive_manifest","archive_piece")
    }
}
