package org.zooway.control.events

import tools.jackson.databind.JsonNode
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.UUID

internal fun JsonNode.string(name: String): String? = get(name)?.takeIf { it.isString }?.stringValue()
internal fun JsonNode.id(name: String) = string(name)?.takeIf { it.isNotBlank() && it.length <= 128 && it.none(Char::isISOControl) }
internal fun JsonNode.time(name: String): Instant? = try {
    string(name)?.let(Instant::parse)
} catch (_: DateTimeParseException) { null }

internal fun counter(counts: JsonNode?, name: String): Long? = counts?.get(name)?.takeIf {
    it.isIntegralNumber && it.canConvertToLong() && it.longValue() >= 0
}?.longValue()

internal fun uuidOrNull(value: String?): UUID? =
    value?.takeIf { it.length == 36 }?.let { runCatching { UUID.fromString(it) }.getOrNull() }

internal class ReportedEvent private constructor(
    val kind: String, val requestId: String, val attemptId: String, val timestamp: Instant, val data: JsonNode,
) {
    companion object {
        fun read(data: JsonNode): ReportedEvent? {
            val version = data.path("schemaVersion")
            if (!version.isIntegralNumber || !version.canConvertToInt() || version.intValue() != 2) return null
            val kind = data.string("event") ?: return null
            val service = if (kind == "request_outcome" || kind == "native_delivery") "gateway" else "protocol"
            if (data.string("service") != service) return null
            return ReportedEvent(kind, data.id("requestId") ?: return null, data.id("attemptId") ?: return null,
                data.time("timestamp") ?: return null, data)
        }
    }
}
