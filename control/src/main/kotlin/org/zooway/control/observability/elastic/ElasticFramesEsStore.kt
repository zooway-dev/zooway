package org.zooway.control.observability.elastic

import org.zooway.control.observability.inference.model.frame
import org.zooway.control.observability.ObservationCursor
import org.zooway.control.observability.epochMicros
import org.zooway.control.observability.inference.model.FrameKey
import org.zooway.control.observability.inference.model.FramePart
import org.zooway.control.observability.inference.model.PortalDelivery
import org.zooway.control.observability.inference.model.inferenceEvents
import org.zooway.control.observability.textValue
import java.time.Instant
import java.util.Base64
import java.util.TreeSet
import tools.jackson.databind.JsonNode

private fun term(field: String, value: Any) = mapOf("term" to mapOf(field to value))
private fun filters(terms: List<Any>) = mapOf("bool" to mapOf("filter" to terms))
private val collectedRaw = mapOf("exists" to mapOf("field" to "collectorState"))
private val ungrouped = mapOf("bool" to mapOf("must_not" to listOf(term("sseBlock",true),collectedRaw)))
private fun sinceMicros(field: String, value: Long) = mapOf("range" to mapOf(field to mapOf("gte" to value)))
// Legacy standalone frame documents used only timestamp. The exact-request timeline compares both
// shapes at PG microsecond precision, including the four search_after tie-breakers.
private val frameClock = mapOf("frameMicros" to mapOf("type" to "long","script" to mapOf("source" to """
    if (doc.containsKey('occurredMicros') && !doc['occurredMicros'].empty) { emit(doc['occurredMicros'].value); }
    else if (doc.containsKey('timestamp') && !doc['timestamp'].empty) {
        def t = doc['timestamp'].value.toInstant(); emit(t.getEpochSecond() * 1000000L + t.getNano() / 1000L);
    }""")))
private fun fieldOrder(name: String, type: String = "keyword") = mapOf(name to mapOf("unmapped_type" to type))

/** Both shapes can exist after a move from Filebeat to push. A previously visible single frame keeps its original time. */
internal fun ElasticLogs.frameAnchors(request: String, cutoff: Instant, after: ObservationCursor?, limit: Int,
                                     delivery: PortalDelivery?): List<ObservationCursor> {
    val best = TreeSet(singleAnchors(request,cutoff,after,limit,delivery))
    val first = maxOf(cutoff.epochMicros(), after?.micros ?: Long.MIN_VALUE)
    val terms = mutableListOf<Any>(term("requestId",request),term("sseBlock",true),sinceMicros("lastMicros",first))
    if (delivery != null) terms += term("attemptId",delivery.attemptId)
    val query = mutableMapOf<String,Any?>("size" to 16,"query" to filters(terms),"sort" to listOf("occurredMicros","collectorId"),
        "_source" to listOf("attemptId","frames.i","frames.t"), "track_total_hits" to false)
    val target = targets.requests("inference", listOf(request), false)
    while (true) {
        val hits = indices.search(target,query).path("hits").path("hits")
        if (hits.isEmpty || best.size == limit && hits.first().path("sort")[0].longValue() > best.last().micros) break
        val candidates = hits.flatMap { hit ->
            val row = hit.path("_source")
            row.path("frames").toList().map { frame ->
                ObservationCursor(frame.path("t").longValue(),frame.path("i").longValue(),row.path("attemptId").asString(),"sse_chunk")
            }
        }.filter { it.micros >= first && (after == null || it > after) }
        // Replay may present an old single or index bucket alongside a new producer block. Resolve
        // the original anchor even when it sorted before "after"; a later copy must not reappear.
        val anchors = preferredAnchors(request, candidates.mapTo(mutableSetOf()) { it.frame() }, cutoff)
        for (frame in anchors) {
            if (after != null && frame <= after) continue
            best.add(frame)
            if (best.size > limit) best.pollLast()
        }
        if (hits.size() < 16) break
        query["search_after"] = hits.last().path("sort")
    }
    return best.toList()
}

private fun ElasticLogs.preferredAnchors(request: String, keys: Set<FrameKey>, cutoff: Instant): Collection<ObservationCursor> {
    val anchors = mutableMapOf<FrameKey, ObservationCursor>()
    val priority = mutableMapOf<FrameKey, Int>()
    val earliest = cutoff.epochMicros()
    fun record(at: Long, key: FrameKey, rank: Int) {
        if (at < earliest || key !in keys || (priority[key] ?: Int.MAX_VALUE) <= rank) return
        anchors[key] = ObservationCursor(at, key.index, key.attempt, key.kind)
        priority[key] = rank
    }
    val fields = listOf("attemptId", "event", "eventIndex", "occurredMicros", "timestamp", "sseBlock", "startedAt", "frames.i", "frames.t")
    frameDocuments(request, keys, fields, listOf(term("piece", 0))) { row ->
        val attempt = row.path("attemptId").asString()
        if (row.path("sseBlock").asBoolean()) {
            val rank = if (row.has("startedAt")) 2 else 1
            for (frame in row.path("frames")) record(frame.path("t").longValue(), FrameKey(attempt, "sse_chunk", frame.path("i").longValue()), rank)
        } else {
            val at = row.get("occurredMicros")?.longValue() ?: Instant.parse(row.path("timestamp").asString()).epochMicros()
            record(at, FrameKey(attempt, row.path("event").asString(), row.path("eventIndex").longValue()), 0)
        }
    }
    return anchors.values
}

private fun ElasticLogs.singleAnchors(request: String, cutoff: Instant, after: ObservationCursor?, limit: Int,
                                      delivery: PortalDelivery?): List<ObservationCursor> {
    val fields = listOf(fieldOrder("frameMicros","long"),fieldOrder("eventIndex","long"),fieldOrder("attemptId"),fieldOrder("event"))
    val terms = mutableListOf<Any>(term("requestId",request),term("piece",0),ungrouped,
        mapOf("terms" to mapOf("event" to inferenceEvents)),sinceMicros("frameMicros",cutoff.epochMicros()))
    if (delivery != null) {
        val delivered = mapOf("bool" to mapOf("filter" to term("attemptId",delivery.attemptId),
            "must_not" to listOf(term("event","send_to_provider"), term("event","send_to_provider_delta"))))
        terms += mapOf("bool" to mapOf("should" to listOf(term("event","chat_requesting"),delivered),"minimum_should_match" to 1))
    }
    val query = mutableMapOf<String,Any?>("size" to limit,"query" to filters(terms),"sort" to fields, "runtime_mappings" to frameClock,
        "track_total_hits" to false,"_source" to false)
    if (after != null) query["search_after"] = listOf(after.micros,after.index,after.identity,after.kind)
    val target = targets.requests("inference",listOf(request), indices.fixedFramesMapped())
    val best = TreeSet<ObservationCursor>()
    while (true) {
        val hits = indices.search(target,query).path("hits").path("hits")
        if (hits.isEmpty) break
        // A replay in the daily index may have a later timestamp than the same logical event in the fixed index.
        val keys = hits.mapTo(hashSetOf()) {
            val s = it.path("sort")
            FrameKey(s[2].asString(),s[3].asString(),s[1].asLong())
        }
        for (anchor in preferredAnchors(request,keys,cutoff)) if (after == null || anchor > after) best.add(anchor)
        if (hits.size() < limit || best.size >= limit) break
        query["search_after"] = hits.last().path("sort")
    }
    return best.take(limit)
}

internal fun ElasticLogs.frameParts(request: String, keys: List<FrameKey>, payload: Boolean, cutoff: Instant): List<FramePart> {
    val singles = singleParts(request,keys,payload,cutoff)
    val wanted = keys.filter { it.kind == "sse_chunk" }.toMutableSet()
    wanted.removeAll(singles.filter { it.piece == 0L }.map { it.frame }.toSet())
    val sourceBlocks = mutableMapOf<FrameKey,FramePart>()
    val legacyBlocks = mutableMapOf<FrameKey,FramePart>()
    val fields = mutableListOf("attemptId","startedAt","frames.i","frames.t","frames.n")
    if (payload) fields.addAll(listOf("frames.utf8","frames.body","frames.logText","frames.bodyTail","frames.output"))
    frameDocuments(request,wanted,fields,listOf(term("sseBlock",true))) { row ->
        val attempt = row.path("attemptId").asString()
        val target = if (row.has("startedAt")) sourceBlocks else legacyBlocks
        for (frame in row.path("frames")) {
            val key = FrameKey(attempt,"sse_chunk",frame.path("i").longValue())
            if (key in wanted && frame.path("t").longValue() >= cutoff.epochMicros()) {
                target.putIfAbsent(key,part(frame,key,0,frame.path("n").longValue(),true,payload))
            }
        }
    }
    return singles + (sourceBlocks + legacyBlocks).values
}

private fun ElasticLogs.singleParts(request: String, keys: List<FrameKey>, payload: Boolean, anchorCutoff: Instant): List<FramePart> {
    val keep = listOf(mapOf("range" to mapOf("piece" to mapOf("gt" to 0))), sinceMicros("frameMicros", anchorCutoff.epochMicros()))
    val extra = listOf(ungrouped, mapOf("bool" to mapOf("should" to keep, "minimum_should_match" to 1)))
    val fields = mutableListOf("attemptId","event","eventIndex","piece","complete","storedBytes")
    if (payload) fields.addAll(listOf("utf8","body","logText","bodyTail","prefixBytes","output"))
    val parts = mutableListOf<FramePart>()
    frameDocuments(request,keys,fields,extra) { row ->
        val key = FrameKey(row.path("attemptId").asString(),row.path("event").asString(),row.path("eventIndex").longValue())
        parts += part(row,key,row.path("piece").longValue(),row.path("storedBytes").asLong(-1),row.path("complete").asBoolean(),payload)
    }
    return parts
}

private fun part(row: JsonNode, key: FrameKey, index: Long, size: Long, complete: Boolean, payload: Boolean): FramePart {
    val body = if (payload) row.elasticBodyBytes() else byteArrayOf()
    val output = if (payload) row.textValue("output")?.let { Base64.getDecoder().decode(it) } else null
    // A pre-sizing record in the fixed index takes the full page budget until its bytes have been fetched.
    val stored = if (size >= 0) size else if (payload) body.size.toLong() + (output?.size ?: 0) else 1_048_576L
    return FramePart(key,index,stored,complete,body,output ?: byteArrayOf(),"")
}

private fun ElasticLogs.frameDocuments(request: String, keys: Collection<FrameKey>, fields: List<String>, extra: List<Any>,
                                       read: (JsonNode) -> Unit) {
    if (keys.isEmpty()) return
    val target = targets.requests("inference",listOf(request), indices.fixedFramesMapped())
    for (group in keys.groupBy { it.attempt to it.kind }.entries.chunked(64)) {
        val events = group.map { (stream,frames) -> filters(listOf(term("attemptId",stream.first),term("event",stream.second),
            mapOf("terms" to mapOf("eventIndex" to frames.map { it.index })))) }
        val selector = mapOf("bool" to mapOf("should" to events,"minimum_should_match" to 1))
        val query = mutableMapOf<String,Any?>("size" to 128, "query" to mapOf("bool" to
            mapOf("filter" to extra + listOf(term("requestId",request),selector), "must_not" to collectedRaw)),
            "sort" to listOf(fieldOrder("attemptId"),fieldOrder("event"),fieldOrder("eventIndex","long"),fieldOrder("piece","long"),"_index",fieldOrder("collectorId")),
            "_source" to fields,"track_total_hits" to false,"runtime_mappings" to frameClock)
        while (true) {
            val hits = indices.search(target,query).path("hits").path("hits")
            hits.forEach { read(it.path("_source")) }
            if (hits.size() < 128) break
            query["search_after"] = hits.last().path("sort")
        }
    }
}
