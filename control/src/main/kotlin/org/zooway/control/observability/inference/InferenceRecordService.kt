package org.zooway.control.observability.inference

import org.zooway.common.i18n.uiText
import org.zooway.common.observability.AttemptRef
import org.zooway.common.observability.evidence.InferenceBodyGzip
import org.zooway.common.observability.evidence.OutboundRequestDelta
import org.zooway.control.config.CAPTURE_DISABLED_DETAIL
import org.zooway.control.config.DeploymentTime
import org.zooway.control.config.INFERENCE_CAPTURE_DISABLED
import org.zooway.control.config.InferenceRetention
import org.zooway.control.observability.ObservationCursor
import org.zooway.control.observability.elastic.ElasticLogs
import org.zooway.control.observability.elastic.frameAnchors
import org.zooway.control.observability.elastic.frameParts
import org.zooway.control.observability.elastic.setElasticBody
import org.zooway.control.observability.epochMicros
import org.zooway.control.observability.external.ExternalObservability
import org.zooway.control.observability.inference.model.FrameKey
import org.zooway.control.observability.inference.model.FramePart
import org.zooway.control.observability.inference.model.PortalDelivery
import org.zooway.control.observability.inference.model.frame
import org.zooway.control.observability.inference.query.InferenceFrameQuery
import org.zooway.control.observability.instantFromMicros
import org.zooway.control.observability.invalidReport
import org.zooway.control.observability.textValue
import org.zooway.control.observability.unavailable
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.time.Instant
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit
import java.util.Base64
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException
import tools.jackson.core.JacksonException
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

@Service
internal class InferenceRecordService(
    private val postgres: InferenceFrameQuery,
    private val storage: InferenceFrameRepo,
    private val mapper: ObjectMapper,
    history: InferenceRetention,
    private val external: ExternalObservability? = null,
) {
    private val retention = history.retention
    val captureEnabled = history.enabled
    val writesExternal get() = captureEnabled && external?.elastic != null
    private val captureErrors = history.capture == "errors-only"
    fun captureSince(): Instant = Instant.now().minus(retention)
    private val objectReader = mapper.readerFor(ObjectNode::class.java).with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)

    fun store(events: List<ObjectNode>, elastic: ElasticLogs? = external?.elastic): Int = prepare(events, elastic)()

    fun prepare(events: List<ObjectNode>, elastic: ElasticLogs? = external?.elastic): () -> Int {
        if (!captureEnabled) return { events.size }
        val now = Instant.now()
        val cutoff = now.minus(retention)
        val future = now.atZone(DeploymentTime.zone).toLocalDate().plusDays(3).atStartOfDay(DeploymentTime.zone).toInstant()
        val batch = mutableListOf<InferencePiece>()
        val documents = mutableMapOf<String, ObjectNode>()
        var expired = 0
        fun collect(event: ObjectNode, packed: MutableList<ObjectNode>?): Boolean {
            val kind = event.textValue("event") ?: invalidReport("Unknown inference event")
            if (event.textValue("service") != service(kind)) invalidReport("Invalid inference source")
            val at = try { Instant.parse(event.textValue("timestamp") ?: invalidReport("Missing inference time")) }
                catch (_: DateTimeParseException) { invalidReport("Invalid inference time") }
            if (at < cutoff) return false
            if (at >= future) invalidReport("Inference time exceeds the prepared partition window")
            // PG stores microseconds. Keep the final nanosecond before midnight on its original day.
            val occurred = at.truncatedTo(ChronoUnit.MICROS)
            val request = event.textValue("requestId") ?: invalidReport("Missing inference request ID")
            val attempt = event.textValue("attemptId") ?: invalidReport("Missing inference attempt ID")
            val complete = event.get("complete")?.takeIf { it.isBoolean } ?: invalidReport("Missing inference frame status")
            val index = number(event, "eventIndex")
            val piece = number(event, "piece")
            val key = InferencePieceId(InferenceStream(request, attempt, kind), index, piece)
            val raw = body(event)
            val output = bytes(event, "output")
            if (elastic != null) {
                val doc = event.deepCopy().put("occurredMicros", occurred.epochMicros())
                    .put("storedBytes",raw.size + (output?.size ?: 0)).put("multipart", piece != 0L || !complete.booleanValue())
                if (doc.has("bodyEncoding")) {
                    doc.remove("bodyEncoding")
                    doc.put("body",raw)
                }
                doc.setElasticBody(raw, elastic.keywordSearch)
                if (packed == null) documents.putIfAbsent(elastic.identity(listOf(request, attempt, kind, index, piece)), doc)
                else packed.add(doc)
            } else {
                batch.add(InferencePiece(key, occurred, complete.booleanValue(), raw, output ?: byteArrayOf(), "", raw.size + (output?.size ?: 0)))
            }
            return true
        }
        for (event in events) {
            if (event.textValue("event") != "sse_block") {
                if (!collect(event, null)) expired++
                continue
            }
            val block = SourceSseBlock(event)
            val kept = if (elastic != null) mutableListOf<ObjectNode>() else null
            // A partially expired source line still contributes one accepted physical line to the receipt.
            if (block.frames.count { collect(it, kept) } == 0) expired++
            else if (kept != null && elastic != null) documents.putIfAbsent(elastic.identity(block.identityFields()), block.document(kept))
        }
        if (elastic != null) documents.values.forEach(elastic.indices::validateAlternateTime)
        return {
            elastic?.storeBodies(documents)
            if (batch.isNotEmpty()) storage.insert(batch)
            expired
        }
    }

    private fun service(kind: String) = when (kind) {
        "chat_requesting", "gateway_error_response" -> "gateway"
        "sse_answer", "sse_chunk", "received_no_stream_info", "send_to_provider", "send_to_provider_delta", "protocol_error_response" -> "protocol"
        else -> invalidReport("Unknown inference event")
    }

    private fun number(event: ObjectNode, name: String) =
        event.get(name)?.takeIf { it.isIntegralNumber && it.canConvertToLong() && it.longValue() >= 0 }?.longValue()
            ?: invalidReport("Invalid inference sequence")

    private fun body(event: ObjectNode): ByteArray {
        val bytes = bytes(event, "body") ?: invalidReport("Missing inference body")
        if (!event.has("bodyEncoding")) return bytes
        if (event.textValue("bodyEncoding") != "gzip") invalidReport("Unknown inference body encoding")
        return try { InferenceBodyGzip.decode(bytes) }
        catch (_: IOException) { invalidReport("Invalid gzip inference body or decompressed size exceeds 192 KiB") }
    }

    private fun bytes(event: ObjectNode, name: String): ByteArray? = event.textValue(name)?.let {
        try { Base64.getDecoder().decode(it) } catch (_: IllegalArgumentException) { invalidReport("Invalid inference bytes") }
    }

    private fun anchors(request: String, after: ObservationCursor?, limit: Int, cutoff: Instant,
                        delivery: PortalDelivery?): List<ObservationCursor> {
        val local = postgres.anchors(request, cutoff, after, limit, delivery)
        val remote = external?.archive ?: return local
        val result = local.toMutableList()
        var position = after
        do {
            val batch = remote.frameAnchors(request, cutoff, position, limit, delivery)
            // Mixed-mode replays can change the reported timestamp. The original PG anchor stays authoritative
            // even when it sorted before this page; an event can still have pieces split between both stores.
            val known = postgres.knownAnchors(request, batch.map { it.frame() }, cutoff)
            result += batch.filter { it.frame() !in known }
            if (batch.size < limit) break
            position = batch.last()
        } while (result.count { it <= position } < limit)
        return result.sorted().take(limit)
    }

    private fun parts(request: String, keys: List<FrameKey>, payload: Boolean, cutoff: Instant): Map<FrameKey,List<FramePart>> {
        val local = postgres.parts(request, keys, payload, cutoff)
        val remote = external?.archive?.frameParts(request, keys, payload, cutoff).orEmpty()
        return (local + remote).distinctBy { it.frame to it.piece }.groupBy { it.frame }
    }

    fun page(request: String, after: String, limit: Int, delivery: PortalDelivery? = null): Map<String,Any?> {
        if (limit !in 1..512) throw ResponseStatusException(HttpStatus.BAD_REQUEST)
        if (!captureEnabled) return mapOf("requestId" to request, "events" to emptyList<Any>(), "nextCursor" to null,
            "capture" to "none", "code" to INFERENCE_CAPTURE_DISABLED, "detail" to CAPTURE_DISABLED_DETAIL)
        val cutoff = Instant.now().minus(retention)
        val position = ObservationCursor.read(after) { id -> postgres.anchors(request,cutoff,null,1,delivery,id).singleOrNull() }
        val candidates = anchors(request, position, limit + 1, cutoff, delivery)
        if (captureErrors && candidates.isEmpty() && position == null) return mapOf("requestId" to request,
            "events" to emptyList<Any>(), "nextCursor" to null, "capture" to "errors-only",
            "code" to "INFERENCE_ERRORS_ONLY", "detail" to uiText("inference.errorsOnly"))
        val sizes = parts(request, candidates.take(limit).map { it.frame() }, false, cutoff)
        var bytes = 0L
        val page = candidates.take(limit).takeWhile { cursor ->
            val accept = bytes < 1_048_576
            // One referenced outbound body can be larger than the entire page budget.
            bytes += if (cursor.kind == "send_to_provider_delta") 1_048_576 else sizes[cursor.frame()].orEmpty().sumOf { it.size }
            accept
        }
        val pieces = parts(request, page.map { it.frame() }, true, cutoff)
        val externalBodies = oldBodies(pieces.values.flatten())
        val events = page.map { cursor ->
            val frame = assemble(pieces[cursor.frame()] ?: throw unavailable(), externalBodies)
            if (cursor.kind == "send_to_provider_delta") outbound(request, cursor, frame, cutoff)
            else render(request, cursor, delivery, frame.body, frame.output, frame.complete)
        }
        return mapOf("requestId" to request,"events" to events,
            "nextCursor" to page.lastOrNull()?.takeIf { candidates.size > page.size }?.token())
    }

    private data class Content(val body: ByteArray, val output: ByteArray, val complete: Boolean)

    private fun oldBodies(parts: List<FramePart>): Map<String, JsonNode> {
        val refs = parts.map { it.elasticId }.filter(String::isNotEmpty)
        return if (refs.isEmpty()) emptyMap() else external?.archive?.readBodies(refs) ?: throw unavailable()
    }

    private fun assemble(parts: List<FramePart>, old: Map<String, JsonNode>): Content {
        val body = ByteArrayOutputStream()
        val output = ByteArrayOutputStream()
        val ordered = parts.sortedBy { it.piece }
        for (p in ordered) {
            if (p.elasticId.isEmpty()) {
                body.write(p.body)
                output.write(p.output)
            } else {
                val doc = old.getValue(p.elasticId)
                body.write(Base64.getDecoder().decode(doc.path("body").asString()))
                doc.textValue("output")?.let { output.write(Base64.getDecoder().decode(it)) }
            }
        }
        val complete = ordered.lastOrNull()?.complete == true && ordered.withIndex().all { (i,p) -> p.piece == i.toLong() }
        return Content(body.toByteArray(), output.toByteArray(), complete)
    }

    private fun outbound(request: String, cursor: ObservationCursor, frame: Content, cutoff: Instant): ObjectNode {
        val item = event(request, cursor.copy(kind = "send_to_provider"), false)
        val changes = if (frame.complete) jsonObject(frame.body) else null
        if (changes == null) return item.put("captureStatus", "incomplete_changes")
        item.set("outboundChanges", changes)
        val (bytes, status) = resolveOutbound(request, changes, cutoff)
        item.put("captureStatus", status)
        if (bytes == null) return item
        return item.put("complete", true).put("logText", bytes.toString(Charsets.UTF_8))
            .also { it.set("payload", objectReader.readValue<ObjectNode>(bytes)) }
    }

    fun referencedOutboundContains(request: String, attempt: String, word: String, cutoff: Instant): Boolean {
        val key = FrameKey(attempt, "send_to_provider_delta", 0)
        val pieces = parts(request, listOf(key), true, cutoff)[key] ?: return false
        val frame = assemble(pieces, oldBodies(pieces))
        if (!frame.complete) return false
        val changes = jsonObject(frame.body) ?: return false
        return resolveOutbound(request, changes, cutoff).first?.toString(Charsets.UTF_8)?.contains(word) == true
    }

    /** Both documents came from one request, checked in a single PG read snapshot. */
    fun restoredOutboundContains(delta: ByteArray, sourceAttempt: String, source: ByteArray, word: String): Boolean {
        val changes = jsonObject(delta) ?: return false
        if (changes.textValue("sourceAttemptId") != sourceAttempt) return false
        val original = jsonObject(source) ?: return false
        return OutboundRequestDelta.restore(mapper, changes, original)?.toString(Charsets.UTF_8)?.contains(word) == true
    }

    private fun resolveOutbound(request: String, changes: ObjectNode, cutoff: Instant): Pair<ByteArray?,String> {
        val attempt = changes.textValue("sourceAttemptId")?.takeIf(AttemptRef::validId) ?: return null to "invalid_changes"
        // Both sources must belong to this exact request. A retry can legitimately reference its first attempt.
        val key = FrameKey(attempt, "chat_requesting", 0)
        val pieces = parts(request, listOf(key), true, cutoff)[key] ?: return null to "source_unavailable"
        val original = assemble(pieces, oldBodies(pieces))
        if (!original.complete) return null to "source_unavailable"
        val bytes = jsonObject(original.body)?.let { OutboundRequestDelta.restore(mapper, changes, it) }
        return if (bytes != null) bytes to "verified" else null to "digest_mismatch"
    }

    private fun jsonObject(raw: ByteArray): ObjectNode? = try { objectReader.readValue<ObjectNode>(raw) }
        catch (_: JacksonException) { null }

    private fun event(request: String, part: ObservationCursor, complete: Boolean): ObjectNode =
        mapper.createObjectNode().put("requestId", request).put("attemptId", part.identity)
            .put("service", service(part.kind)).put("event", part.kind).put("timestamp", instantFromMicros(part.micros).toString()).put("complete", complete)

    private fun render(request: String, part: ObservationCursor, delivery: PortalDelivery?, raw: ByteArray, output: ByteArray, complete: Boolean): ObjectNode {
        val item = event(request, part, complete)
        if (delivery == null || part.kind == "chat_requesting") item.put("logText", raw.toString(Charsets.UTF_8))
        if (part.kind == "sse_chunk") {
            item.put("sseIndex", part.index)
            if (output.isNotEmpty()) item.put("sseDelta", output.toString(Charsets.UTF_8))
            return item
        }
        try {
            val payload = if (part.kind == "sse_answer") objectReader.readValue<ObjectNode>(raw) else mapper.readTree(raw)
            if (part.kind == "sse_answer" && payload is ObjectNode) {
                val visible = mapper.createArrayNode()
                val text = StringBuilder()
                for (entry in payload.path("parts")) {
                    val type = entry.path("type").asString()
                    if (type == "text") text.append(entry.path("value").asString(""))
                    if (delivery == null || type in portalAnswerParts) visible.add(entry)
                }
                if (delivery != null) {
                    payload.set("parts", visible)
                    payload.remove(listOf("protocol", "usage"))
                }
                if (text.isNotEmpty()) item.put("sseDelta", text.toString())
            }
            if (part.kind == "received_no_stream_info" && delivery?.publicModel != null && payload is ObjectNode && payload.has("model")) {
                payload.put("model", delivery.publicModel)
            }
            item.set("payload", payload)
        } catch (_: JacksonException) { /* Partial or non-JSON provider response. */ }
        return item
    }
}

// The portal can see the delivered answer and its tools. Opaque provider extensions and native metadata are admin-only.
private val portalAnswerParts = setOf("text", "reasoning", "reasoning_summary", "refusal", "transcript", "tool_name",
    "tool_id", "tool_arguments", "tool_input", "tool_call", "media", "audio", "code", "code_result", "redacted_reasoning")
