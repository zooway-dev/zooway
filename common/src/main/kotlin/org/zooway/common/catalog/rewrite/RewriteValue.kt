package org.zooway.common.catalog.rewrite

import org.zooway.common.id.UuidV7
import org.zooway.common.observability.AttemptRef
import java.security.SecureRandom
import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.HexFormat
import java.util.Locale
import java.util.UUID
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory

/** Owned by one attempt. Sampling the same generated identifier in the body and either header reuses its value. */
class RewriteValues(val attempt: AttemptRef, val publicModel: String, val now: Instant = Instant.now()) {
    private val ids = mutableMapOf<String, String>()

    internal fun identifier(source: String, length: Int): String = ids.getOrPut(source) {
        when (source) {
            "uuid-v4" -> UUID.randomUUID().toString()
            "uuid-v7" -> UuidV7.create(now.toEpochMilli()).toString()
            "uuid-hex" -> UUID.randomUUID().toString().replace("-", "")
            else -> HexFormat.of().formatHex(ByteArray((length + 1) / 2).also(random::nextBytes)).take(length)
        }
    }

    private companion object { val random = SecureRandom() }
}

private val nodes = JsonNodeFactory.instance
private val httpDate = DateTimeFormatter.ofPattern("EEE, dd MMM uuuu HH:mm:ss 'GMT'", Locale.US).withZone(ZoneOffset.UTC)
private const val MAX_BYTES = 2048

private fun bounded(text: String): String {
    require(text.length <= MAX_BYTES && text.toByteArray().size <= MAX_BYTES && '\u0000' !in text) { "Invalid rewrite value size" }
    return text
}

// Restrict date pattern symbols and width before invoking the JDK. In particular, no nested optional sections.
private fun customTime(spec: String): DateTimeFormatter {
    val zone = spec.substringBefore(':')
    val format = spec.substringAfter(':', "")
    require(zone.length in 1..64 && format.length in 1..48)
    var offset = 0
    var hasTime = false
    while (offset < format.length) {
        val ch = format[offset]
        if (ch in "-/:. ") {
            offset++
            continue
        }
        val width = when (ch) {
            'y' -> 4
            'M', 'd', 'H', 'm', 's' -> 2
            'S' -> 3
            else -> throw IllegalArgumentException("Unsupported time format")
        }
        require(format.startsWith(ch.toString().repeat(width), offset) && format.getOrNull(offset + width) != ch)
        hasTime = true
        offset += width
    }
    require(hasTime)
    return try {
        DateTimeFormatter.ofPattern(format, Locale.ROOT).withZone(ZoneId.of(zone))
    } catch (_: DateTimeException) {
        throw IllegalArgumentException("Unknown time zone")
    }
}

private class Segment(val key: String?, val emit: (RewriteValues) -> String)

private fun source(raw: String): Segment {
    val name = raw.substringBefore(':').replace('_', '-')
    val arg = raw.substringAfter(':', "")
    require(':' !in raw || name == "random-hex" || name == "time") { "Unexpected generator argument" }
    return when (name) {
        "unix-seconds" -> Segment(name) { it.now.epochSecond.toString() }
        "unix-millis" -> Segment(name) { it.now.toEpochMilli().toString() }
        "iso-8601-utc" -> Segment(name) { it.now.toString() }
        "http-date" -> Segment(name) { httpDate.format(it.now) }
        "request-id" -> Segment(name) { it.attempt.requestId() }
        "attempt-id" -> Segment(name) { it.attempt.attemptId() }
        "public-model" -> Segment(name) { it.publicModel }
        "uuid-v4", "uuid-v7", "uuid-hex" -> Segment(name) { it.identifier(name, 0) }
        "random-hex" -> {
            val length = requireNotNull(arg.toIntOrNull())
            require(length in 1..64 && length.toString() == arg)
            Segment(name) { it.identifier("random-hex:$length", length) }
        }
        "time" -> {
            val formatter = customTime(arg)
            Segment(name) { formatter.format(it.now) }
        }
        else -> throw IllegalArgumentException("Unknown rewrite generator")
    }
}

/** Immutable, typed and compiled off the request path. A template is always text, even for one numeric token. */
class RewriteValue private constructor(
    private val literal: JsonNode?, private val segments: List<Segment>, internal val numeric: Boolean,
) {
    val usesAttemptId = segments.any { it.key == "attempt-id" }

    fun text(values: RewriteValues): String {
        literal?.let { return it.asString() }
        if (segments.size == 1) return bounded(segments.single().emit(values))
        return bounded(buildString {
            for (part in segments) {
                append(part.emit(values))
                require(length <= MAX_BYTES) { "Expanded rewrite is too long" }
            }
        })
    }

    fun json(values: RewriteValues): JsonNode {
        literal?.let { return it }
        val result = text(values)
        return if (numeric) nodes.numberNode(result.toLong()) else nodes.stringNode(result)
    }

    companion object {
        fun compile(value: JsonNode?, template: String?, generator: String?): RewriteValue {
            require(listOfNotNull(value, template, generator).size == 1) { "Select exactly one rewrite value source" }
            if (value != null) {
                require(value.isString || value.isBoolean || value.isNumber && value.doubleValue().isFinite()) { "Expected JSON scalar" }
                bounded(value.asString())
                return RewriteValue(value, emptyList(), value.isNumber)
            }
            if (generator != null) {
                val token = source(bounded(generator))
                return RewriteValue(null, listOf(token), token.key == "unix-seconds" || token.key == "unix-millis")
            }
            return RewriteValue(null, tokenize(bounded(requireNotNull(template))), false)
        }

        private fun tokenize(text: String): List<Segment> {
            val parts = mutableListOf<Segment>()
            var offset = 0
            var variables = 0
            while (offset < text.length) {
                val start = text.indexOf("\${", offset).let { if (it < 0) text.length else it }
                if (start > offset) {
                    val literal = text.substring(offset, start)
                    parts.add(Segment(null) { literal })
                }
                if (start == text.length) break
                val end = text.indexOf('}', start + 2)
                require(end > start + 2 && ++variables <= 16) { "Invalid template or too many placeholders" }
                val key = text.substring(start + 2, end)
                require('{' !in key && '$' !in key) { "Nested templates are not supported" }
                parts.add(source(key))
                offset = end + 1
            }
            require(variables > 0) { "A template requires a placeholder" }
            return parts
        }
    }
}
