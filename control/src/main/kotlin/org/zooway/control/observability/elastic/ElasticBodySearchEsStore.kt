package org.zooway.control.observability.elastic

import org.zooway.common.i18n.uiText
import org.zooway.control.http.HistoryWindow
import org.zooway.control.observability.epochMicros
import org.zooway.control.observability.inference.model.FrameKey
import org.zooway.control.observability.inference.model.FramePart
import org.zooway.control.observability.inference.model.LEGACY_SEARCH_BYTES
import org.zooway.control.observability.inference.model.LEGACY_SEARCH_EVENTS
import org.zooway.control.observability.inference.model.MAX_SEARCH_REQUESTS
import org.zooway.control.observability.inference.model.inferenceEvents
import org.zooway.control.observability.inference.model.searchTooBroad
import org.zooway.control.observability.unavailable
import java.time.Instant
import java.util.Base64
import tools.jackson.databind.JsonNode

/** New body documents use the ES analyzer. Only pre-index history and matching blocks at the time boundary need bytes. */
internal fun ElasticLogs.matchingRequests(word: String, from: Instant, to: Instant, requests: Set<String>? = null): Array<String> {
    if (word.isEmpty() || from >= to || requests?.isEmpty() == true) return emptyArray()
    val block = mapOf("term" to mapOf("sseBlock" to true))
    val micros = searchMicros(from) until searchMicros(to)
    val contained = allOf(block, range("occurredMicros", "gte", micros.first), range("lastMicros", "lt", searchMicros(to)))
    val overlaps = allOf(block, range("lastMicros", "gte", micros.first), range("occurredMicros", "lt", searchMicros(to)))
    val estimate = anyOf(allOf(targets.coveringDates("timestamp",from,to),without(block)),overlaps)
    val target = targets.window("inference", from, to, indexFilter = estimate)
    val time = targets.dates(target,"timestamp",from,to)
    val normalTime = allOf(time, without(block))
    val possible = anyOf(normalTime, overlaps)
    val ordinary = mapOf("terms" to mapOf("event" to inferenceEvents - "send_to_provider_delta"))
    val kinds = anyOf(ordinary, allOf(mapOf("term" to mapOf("event" to "send_to_provider_delta")), indexedDelta))
    val events = if (requests == null) kinds else allOf(kinds,mapOf("terms" to mapOf("requestId" to requests)))
    val ready = mapOf("term" to mapOf("bodyPhraseReady" to true))
    val phrases = anyOf(phrase("bodyPhrase",word),phrase("frames.bodyPhrase",word))
    // A block written during an upgrade may have old raw frames and new indexed frames together.
    val searchable = allOf(events, phrases, anyOf(normalTime, contained))
    val result = indices.search(target, mapOf("size" to 0, "track_total_hits" to false, "query" to searchable,
        "aggs" to mapOf("ids" to mapOf("terms" to mapOf("field" to "requestId", "size" to MAX_SEARCH_REQUESTS + 1)))))
    val ids = result.path("aggregations").path("ids")
    if (ids.path("sum_other_doc_count").asLong() != 0L || ids.path("buckets").size() > MAX_SEARCH_REQUESTS)
        searchTooBroad(uiText("inference.matches", MAX_SEARCH_REQUESTS))
    val matches = ids.path("buckets").mapTo(mutableSetOf()) { it.path("key").asString() }
    if (requests != null && matches.size == requests.size) return matches.toTypedArray()

    // Flattened arrays retain a position gap between frame texts. For a block spanning either date boundary
    // ES highlights the matching array values; accept only those whose corresponding frame is inside the range.
    val edge = allOf(events, overlaps, without(contained), phrase("frames.bodyPhrase",word))
    val highlight = mapOf("pre_tags" to listOf(""),"post_tags" to listOf(""),
        "fields" to mapOf("frames.bodyPhrase" to mapOf("number_of_fragments" to 0)))
    val edgeQuery = mapOf("query" to edge, "highlight" to highlight, "size" to LEGACY_SEARCH_EVENTS + 1,
        "_source" to listOf("requestId","frames.t","frames.logText"),"track_total_hits" to false)
    val boundary = indices.search(target, edgeQuery).path("hits").path("hits")
    if (boundary.size() > LEGACY_SEARCH_EVENTS) searchTooBroad(uiText("inference.boundary"))
    for (hit in boundary) {
        val doc = hit.path("_source")
        val texts = hit.path("highlight").path("frames.bodyPhrase").mapTo(hashSetOf()) { it.asString() }
        if (doc.path("frames").any { it.path("t").asLong() in micros && it.path("logText").asString() in texts })
            matches += doc.path("requestId").asString()
    }
    if (requests != null && matches.size == requests.size) return matches.toTypedArray()
    legacyMatches(target, allOf(events, possible, without(ready), mapOf("exists" to mapOf("field" to "requestId"))), word, time, micros, matches)
    if (matches.size > MAX_SEARCH_REQUESTS) searchTooBroad(uiText("inference.matches", MAX_SEARCH_REQUESTS))
    return matches.toTypedArray()
}

private fun allOf(vararg clauses: Map<String,Any>) = mapOf("bool" to mapOf("filter" to clauses.toList()))
// A whole-envelope index from an older installation can already have bodyPhraseReady=true.
internal val indexedDelta = allOf(mapOf("term" to mapOf("bodyPhraseReady" to true)),
    mapOf("term" to mapOf("deltaValuesIndexed" to true)))
private fun anyOf(vararg clauses: Map<String,Any>) = mapOf("bool" to mapOf("should" to clauses.toList(),"minimum_should_match" to 1))
private fun without(clause: Map<String,Any>) = mapOf("bool" to mapOf("must_not" to clause))
private fun range(field: String, op: String, value: Long) = mapOf("range" to mapOf(field to mapOf(op to value)))
private fun phrase(field: String, word: String) = mapOf("match_phrase" to mapOf(field to word))
internal fun searchMicros(time: Instant): Long = HistoryWindow.sqlBound(time).toInstant().epochMicros()

private fun ElasticLogs.legacyMatches(target: String, filter: Map<String,Any>, word: String, time: Map<String,Any>, micros: LongRange,
                                      matches: MutableSet<String>) {
    val metadata = listOf("requestId","attemptId","event","eventIndex","storedBytes","sseBlock","frames.n")
    val candidates = indices.search(target, mapOf("query" to filter, "size" to LEGACY_SEARCH_EVENTS + 1,
        "track_total_hits" to false,"_source" to metadata)).path("hits").path("hits")
    if (candidates.size() > LEGACY_SEARCH_EVENTS) searchTooBroad(uiText("inference.legacy"))
    val singles = mutableSetOf<Pair<String,FrameKey>>()
    var remaining = LEGACY_SEARCH_BYTES
    for (hit in candidates) {
        val doc = hit.path("_source")
        val request = doc.path("requestId").asString()
        if (request in matches) continue
        if (!doc.path("sseBlock").asBoolean()) {
            singles += request to FrameKey(doc.path("attemptId").asString(),doc.path("event").asString(),doc.path("eventIndex").asLong())
            continue
        }
        remaining -= doc.path("frames").sumOf { it.path("n").asLong() }
        if (remaining < 0) searchTooBroad(uiText("inference.legacySize"))
        val row = indices.http.json("POST","/${hit.path("_index").asString()}/_mget",
            mapOf("ids" to listOf(hit.path("_id").asString()))).path("docs").single().path("_source")
        if (row.path("frames").any { it.path("t").asLong() in micros &&
                word in it.elasticBodyBytes().toString(Charsets.UTF_8) }) matches += request
    }
    for ((request,key) in singles) {
        if (request in matches) continue
        val filter = allOf(mapOf("term" to mapOf("requestId" to request)), mapOf("term" to mapOf("attemptId" to key.attempt)),
            mapOf("term" to mapOf("event" to key.kind)), mapOf("term" to mapOf("eventIndex" to key.index)), without(mapOf("term" to mapOf("sseBlock" to true))),
            time)
        val hits = indices.search(target,mapOf("size" to LEGACY_SEARCH_EVENTS+1, "query" to filter,
            "_source" to listOf("piece","storedBytes"),"track_total_hits" to false)).path("hits").path("hits").toList()
        if (hits.size > LEGACY_SEARCH_EVENTS) searchTooBroad(uiText("inference.fragments"))
        remaining -= hits.sumOf { it.path("_source").path("storedBytes").asLong(192L * 1024) }
        if (remaining < 0) searchTooBroad(uiText("inference.legacySize"))
        if (hits.isNotEmpty() && legacyFrameContains(hits,key,word)) matches += request
    }
}

// Fixed-index rows can predate occurredMicros, collectorId and PG locators. Fetch precisely the pieces
// selected by timestamp and logical identity. If present twice, prefer the original fixed-index bytes.
private fun ElasticLogs.legacyFrameContains(hits: List<JsonNode>, key: FrameKey, word: String): Boolean {
    val pieces = hits.sortedBy { it.path("_index").asString() }.distinctBy { it.path("_source").path("piece").asLong() }
    val docs = pieces.map { mapOf("_index" to it.path("_index").asString(), "_id" to it.path("_id").asString(),
        "_source" to listOf("body","utf8","logText","bodyTail","prefixBytes","piece")) }
    val result = indices.http.json("POST","/_mget",mapOf("docs" to docs)).path("docs")
    if (result.size() != docs.size || result.any { !it.path("found").asBoolean() }) throw unavailable()
    val parts = result.toList().map {
        val row = it.path("_source")
        val bytes = row.elasticBodyBytes()
        FramePart(key,row.path("piece").asLong(),bytes.size.toLong(),true,bytes,byteArrayOf(),"")
    }
    return containsAcrossPieces(emptyList(),parts,word)
}

internal fun ElasticLogs.outboundReferences(since: Instant, until: Instant): Sequence<List<Pair<String,String>>> = sequence {
    val target = targets.window("inference",since,until)
    val filters = listOf(mapOf("term" to mapOf("event" to "send_to_provider_delta")),
        mapOf("term" to mapOf("piece" to 0)), targets.dates(target,"timestamp",since,until))
    val sort = listOf("requestId","attemptId").map { mapOf(it to mapOf("unmapped_type" to "keyword")) } + "_index"
    val query = mutableMapOf<String,Any>("size" to 128, "_source" to false, "track_total_hits" to false,
        "query" to mapOf("bool" to mapOf("filter" to filters, "must_not" to indexedDelta)), "sort" to sort)
    var previous: Pair<String,String>? = null
    while (true) {
        val hits = indices.search(target, query).path("hits").path("hits")
        if (hits.isEmpty) break
        val distinct = mutableListOf<Pair<String,String>>()
        for (row in hits) {
            val key = row.path("sort")[0].asString() to row.path("sort")[1].asString()
            if (key != previous) distinct += key // The same historical event can also exist in the fixed index.
            previous = key
        }
        if (distinct.isNotEmpty()) yield(distinct)
        if (hits.size() < 128) break
        query["search_after"] = hits.last().path("sort")
    }
}

internal fun ElasticLogs.containsAcrossPieces(local: List<FramePart>, remote: List<FramePart>, word: String): Boolean {
    val references = local.map { it.elasticId }.filter(String::isNotEmpty)
    val bodies = if (references.isEmpty()) emptyMap() else readBodies(references)
    val needle = word.toByteArray().toString(Charsets.ISO_8859_1)
    var previous = -1L
    var tail = ""
    for (part in (local + remote).distinctBy { it.piece }.sortedBy { it.piece }) {
        if (part.piece != previous + 1) tail = ""
        val raw = if (part.elasticId.isEmpty()) part.body else Base64.getDecoder().decode(bodies.getValue(part.elasticId).path("body").asString())
        val text = tail + raw.toString(Charsets.ISO_8859_1)
        if (needle in text) return true
        tail = text.takeLast(needle.length-1)
        previous = part.piece
    }
    return false
}
