package org.zooway.control.billing.mq

import org.zooway.control.events.ReportedEvent
import tools.jackson.core.JacksonException
import tools.jackson.databind.ObjectMapper

internal class InvalidReceipt(reason: String) : RuntimeException(reason)

internal fun ObjectMapper.receipt(raw: ByteArray): ReportedEvent {
    val tree = try { readTree(raw) } catch (_: JacksonException) { throw InvalidReceipt("invalid_json") }
    return tree?.let(ReportedEvent::read) ?: throw InvalidReceipt("invalid_envelope")
}
