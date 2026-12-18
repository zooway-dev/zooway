package org.zooway.control.observability.inference

import org.zooway.common.observability.reporting.capture.InferenceLog
import org.zooway.control.observability.elastic.SSE_BLOCK_FRAMES
import org.zooway.control.observability.elastic.compactFrame
import org.zooway.control.observability.instantFromMicros
import org.zooway.control.observability.invalidReport
import org.zooway.control.observability.textValue
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode

/** Children only supply frame data. Their ownership and visibility always come from the enclosing attempt. */
internal class SourceSseBlock(row: ObjectNode) {
    val frames: List<ObjectNode>

    init {
        if (row.has("bodyEncoding")) invalidReport("SSE blocks have no encoded body")
        if (row.textValue("service") != "protocol") invalidReport("Invalid SSE block source")
        val request = row.textValue("requestId") ?: invalidReport("Missing SSE block request ID")
        val attempt = row.textValue("attemptId") ?: invalidReport("Missing SSE block attempt ID")
        val children = row.path("frames")
        if (!children.isArray || children.size() !in 1..InferenceLog.SSE_BLOCK_FRAMES) invalidReport("Invalid SSE block size")
        var bytes = 0L
        var previous = -1L
        frames = children.toList().map { child ->
            if (child.has("bodyEncoding")) invalidReport("SSE block frame bodies must use plain Base64")
            val index = child.path("eventIndex").takeIf { it.isIntegralNumber && it.canConvertToLong() }?.longValue()
                ?: invalidReport("Invalid SSE block event index")
            if (index < 0 || previous >= 0 && index - 1 != previous) invalidReport("Invalid SSE block sequence")
            previous = index
            val timestamp = child.textValue("timestamp") ?: invalidReport("Missing SSE frame time")
            val body = child.textValue("body") ?: invalidReport("Missing SSE frame body")
            val output = child.textValue("output")
            if (child.has("output") && output == null) invalidReport("Invalid SSE frame output")
            bytes += decodedSize(body) + (output?.let(::decodedSize) ?: 0)
            if (bytes > InferenceLog.SSE_BLOCK_BYTES) invalidReport("SSE block exceeds 32 KiB")
            JsonNodeFactory.instance.objectNode().put("schemaVersion", 2).put("event", "sse_chunk").put("service", "protocol")
                .put("requestId", request).put("attemptId", attempt).put("timestamp", timestamp)
                .put("eventIndex", index).put("piece", 0).put("complete", true).put("body", body)
                .also { if (output != null) it.put("output", output) }
        }
        if (row.textValue("timestamp") != frames.first().textValue("timestamp")) invalidReport("Invalid SSE block start time")
    }

    // After optional Base64 padding is removed the encoded characters carry six bits each.
    // The normal frame reader validates the encoding and decodes each retained frame exactly once.
    private fun decodedSize(text: String): Long {
        val padding = if (text.endsWith("==")) 2 else if (text.endsWith('=')) 1 else 0
        return (text.length - padding) * 6L / 8
    }

    fun identityFields() = listOf("source-sse", frames.first().textValue("requestId"),
        frames.first().textValue("attemptId"), frames.first().path("eventIndex").longValue(), frames.last().path("eventIndex").longValue())

    fun document(kept: List<ObjectNode>): ObjectNode {
        val first = frames.first()
        val earliest = kept.minOf { it.path("occurredMicros").longValue() }
        val latest = kept.maxOf { it.path("occurredMicros").longValue() }
        val row = JsonNodeFactory.instance.objectNode().put("event", "sse_chunk").put("service", "protocol")
            .put("requestId", first.textValue("requestId")).put("attemptId", first.textValue("attemptId"))
            .put("startedAt", first.textValue("timestamp")).put("timestamp", instantFromMicros(latest).toString())
            .put("occurredMicros", earliest).put("lastMicros", latest).put("sseBlock", true)
            .put("piece", 0).put("complete", true).put("frameCount", kept.size)
            .put("bodyPhraseReady", kept.all { it.path("bodyPhraseReady").asBoolean() })
        val indices = row.putArray("eventIndex")
        val values = row.putArray("frames")
        for (doc in kept) {
            indices.add(doc.path("eventIndex").longValue())
            values.add(compactFrame(doc))
            if (!doc.has("logText")) row.put("scanBody", true)
        }
        return row
    }
}
