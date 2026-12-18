package org.zooway.control.observability.elastic

import org.zooway.common.observability.reporting.capture.InferenceLog
import org.zooway.control.observability.invalidReport
import org.zooway.control.observability.unavailable
import java.util.Base64
import tools.jackson.core.JacksonException
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

// The next piece carries its own search context, even on another pod or in an earlier reporting batch.
internal fun ObjectNode.setElasticBody(raw: ByteArray, search: Boolean) {
    for (field in listOf("utf8", "logText", "prefixBytes", "bodyTail", "scanBody", "frames", "sseBlock", "deltaValuesIndexed")) remove(field)
    val supplied = get("searchPrefix")
    remove("searchPrefix")
    if (path("event").asString("") == "send_to_provider_delta") {
        setOutboundDelta(raw, search)
        return
    }
    val prefix = if (search && supplied != null) {
        val maxEncoded = (InferenceLog.SearchTail.MAX_BYTES + 2) / 3 * 4
        if (path("piece").asLong() == 0L || !supplied.isString || supplied.asString().length > maxEncoded) invalidReport("Invalid inference search prefix")
        val decoded = try { Base64.getDecoder().decode(supplied.asString()) } catch (_: IllegalArgumentException) { invalidReport("Invalid inference search prefix") }
        if (decoded.size > InferenceLog.SearchTail.MAX_BYTES) invalidReport("Invalid inference search prefix")
        decoded
    } else byteArrayOf()
    val joined = if (prefix.isEmpty()) raw else prefix + raw
    val stop = if (search) utf8End(joined) else joined.size
    val text = String(joined, 0, stop, Charsets.UTF_8)
    val reversible = '\uFFFD' !in text || text.toByteArray().contentEquals(joined.copyOf(stop))
    if (reversible) {
        remove("body")
        put(if (search) "logText" else "utf8", text)
        if (stop < joined.size) put("bodyTail", Base64.getEncoder().encodeToString(joined.copyOfRange(stop, joined.size)))
        if (prefix.isNotEmpty()) put("prefixBytes", prefix.size)
    } else if (search) {
        // Genuinely invalid UTF-8 keeps the original bytes; valid text on the same piece can still be searched.
        put("logText", text)
    }
    val ready = search && (path("piece").asLong() == 0L || supplied != null)
    put("bodyPhraseReady", ready)
    if (!ready) put("scanBody", true)
}

private fun ObjectNode.setOutboundDelta(raw: ByteArray, search: Boolean) {
    val text = raw.toString(Charsets.UTF_8)
    val utf8 = '\uFFFD' !in text || text.toByteArray().contentEquals(raw)
    if (utf8) {
        remove("body")
        put("utf8", text)
    }
    val values = if (search && utf8 && path("piece").asLong() == 0L && path("complete").asBoolean())
        outboundSearchValues(text) else null
    put("bodyPhraseReady", values != null)
    if (values == null) {
        put("scanBody", true)
        return
    }
    val indexed = putArray("logText")
    for (value in values) indexed.add(value)
    // Earlier push and pull versions also marked complete, whole-envelope logText as phrase-ready.
    put("deltaValuesIndexed", true)
}

private fun outboundSearchValues(text: String): Set<String>? = try {
    JsonMapper.shared().createParser(text).use { parser ->
        if (parser.nextToken() != JsonToken.START_OBJECT) return null
        val headers = mutableMapOf<String,String>()
        val patch = linkedSetOf<String>()
        val template = linkedSetOf<String>()
        var hasPatch = false
        var hasTemplate = false
        parser.forFields { name ->
            when (name) {
                "outboundModel","inboundProtocol","outboundProtocol" -> if (parser.currentToken() == JsonToken.VALUE_STRING) headers[name] = parser.string
                "set" -> if (parser.currentToken() == JsonToken.START_OBJECT) { hasPatch = true; parser.addLiterals(patch) }
                "arrays" -> parser.addArrayEdits(patch)
                "template" -> { hasTemplate = true; parser.addLiterals(template) } // A whole-object reference has a null template.
            }
        }
        if (parser.nextToken() != null) return null
        val model = headers["outboundModel"] ?: return null
        when {
            hasTemplate -> (listOfNotNull(model, headers["inboundProtocol"], headers["outboundProtocol"]) + template).toSet()
            hasPatch -> setOf(model) + patch
            else -> null
        }
    }
} catch (_: JacksonException) { null }

private fun JsonParser.addArrayEdits(values: MutableSet<String>) = forFields {
    forFields { edit -> if (edit == "items") addLiterals(values) }
}

private fun JsonParser.forFields(visit: (String) -> Unit) {
    if (currentToken() != JsonToken.START_OBJECT) return
    while (true) {
        val name = nextName() ?: break
        nextToken()
        visit(name)
        skipChildren()
    }
}

private fun JsonParser.addLiterals(values: MutableSet<String>) {
    var depth = 0
    var token = currentToken()
    do {
        when {
            token.isStructStart -> depth++
            token.isStructEnd -> depth--
            // Numeric token text preserves precision, trailing zeroes and the spelling of exponents in the wire.
            token.isScalarValue && token != JsonToken.VALUE_NULL -> values += string
        }
        if (depth == 0) return
        token = nextToken() ?: return
    } while (true)
}

// A network boundary may fall inside one UTF-8 scalar. Keep its last 1–3 bytes outside the indexed text.
private fun utf8End(bytes: ByteArray): Int {
    for (i in bytes.lastIndex downTo maxOf(0, bytes.size - 3)) {
        val b = bytes[i].toInt() and 255
        val expected = when (b) {
            in 128..191 -> continue
            in 194..223 -> 2
            in 224..239 -> 3
            in 240..244 -> 4
            else -> 1
        }
        if (bytes.size - i < expected) return i
        break
    }
    return bytes.size
}

internal fun JsonNode.elasticBodyBytes(): ByteArray {
    get("utf8")?.let { return it.asString().toByteArray() }
    get("body")?.let { return Base64.getDecoder().decode(it.asString()) }
    val text = get("logText")?.asString()?.toByteArray() ?: throw unavailable()
    val bytes = get("bodyTail")?.let { text + Base64.getDecoder().decode(it.asString()) } ?: text
    val skip = path("prefixBytes").asInt(0)
    if (skip !in 0..bytes.size) throw unavailable()
    return if (skip == 0) bytes else bytes.copyOfRange(skip, bytes.size)
}

// Common small SSE deltas fill at most 32 KiB of raw body + output per block. Large or multipart
// frames keep their single-piece identity so one unusual tool result cannot balloon an updated block.
internal const val SSE_BLOCK_FRAMES = 64
internal fun packableSse(doc: ObjectNode): Boolean = doc.path("event").asString() == "sse_chunk" &&
    !doc.path("sseBlock").asBoolean() &&
    doc.path("piece").asLong() == 0L && doc.path("complete").asBoolean() && doc.path("storedBytes").asLong() <= 512

internal fun compactFrame(doc: ObjectNode): ObjectNode {
    val frame = tools.jackson.databind.node.JsonNodeFactory.instance.objectNode()
        .put("i", doc.path("eventIndex").longValue()).put("t", doc.path("occurredMicros").longValue())
        .put("n", doc.path("storedBytes").intValue())
    for (field in listOf("body","utf8","logText","bodyTail","output")) doc.get(field)?.let { frame.set(field,it) }
    return frame
}
