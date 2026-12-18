package org.zooway.control.observability

import java.math.BigInteger
import java.security.MessageDigest
import org.springframework.http.HttpStatusCode
import org.springframework.web.server.ResponseStatusException
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectReader
import tools.jackson.databind.node.ObjectNode

internal const val MAX_REPORTED_EVENT_BYTES = 16 * 1024 * 1024
internal fun isReportSegment(value: String) = value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }
internal fun invalidReport(reason: String): Nothing = throw ResponseStatusException(HttpStatusCode.valueOf(422), reason)
internal fun JsonNode.textValue(key: String): String? = get(key)?.takeIf { it.isString }?.stringValue()
internal fun JsonNode.storedHttpStatus(): Int = get("httpStatus")?.takeIf { it.isIntegralNumber && it.canConvertToInt() }
    ?.intValue()?.takeIf { it in 100..599 } ?: -1
internal fun JsonNode.storedDurationMs(): Long = get("durationMs")?.takeIf { it.isIntegralNumber && it.canConvertToLong() }
    ?.longValue()?.takeIf { it >= 0 } ?: -1L
internal fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

internal fun ObjectReader.readReportEvent(role: String, bytes: ByteArray, start: Int = 0, length: Int = bytes.size): ObjectNode {
    val event = try {
        readValue<ObjectNode?>(bytes, start, length)
    } catch (_: JacksonException) {
        invalidReport("Invalid JSONL object")
    } ?: invalidReport("Invalid JSONL object")
    val version = event.get("schemaVersion")
    if (version == null || !version.isIntegralNumber || version.bigIntegerValue() != BigInteger.TWO)
        invalidReport("Unsupported JSONL event schema")
    val service = event.textValue("service")
    if ((service != "gateway" && service != "protocol") || (role == "protocol" && service != role))
        invalidReport("Invalid event service")
    if (event.textValue("event").isNullOrBlank()) invalidReport("Missing event name")
    return event
}
