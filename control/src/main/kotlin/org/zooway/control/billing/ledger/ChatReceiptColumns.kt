package org.zooway.control.billing.ledger

import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.exc.JsonNodeException
import tools.jackson.databind.node.ObjectNode

/** These values are reconstructed from the booked row. An omitted or different wire value remains explicit. */
internal fun ObjectMapper.attemptReceiptColumns(start: Boolean, at: Instant?, provider: String?, endpoint: String?,
                                                model: String?, hit: Long, miss: Long, output: Long,
                                                write: Long, write1h: Long): ObjectNode {
    val columns = createObjectNode().put(if (start) "timestamp" else "startedAt", receiptTime(at))
        .put("providerId",provider.orEmpty()).put("endpointId",endpoint.orEmpty()).put("publicModel",model.orEmpty())
        .put("model",model.orEmpty()).put("api","openai-chat")
    if (start) return columns
    columns.put("usageFinal",true).put("channelCompleted",true)
    val meter = columns.putObject("reconciliation").put("status","consistent")
    if (hit >= 0) meter.put("cacheHitTokens",hit)
    if (miss >= 0) meter.put("cacheMissTokens",miss)
    if (output >= 0) meter.put("outputTokens",output)
    if (write >= 0) meter.put("cacheWriteTokens",write)
    if (write1h >= 0) meter.put("cacheWrite1hTokens",write1h)
    if (hit >= 0 && miss >= 0 && hit <= Long.MAX_VALUE - miss) {
        val input = hit + miss
        meter.put("inputTokens",input)
        if (output >= 0 && output <= Long.MAX_VALUE - input) meter.put("totalTokens",input + output)
    }
    return columns
}

internal fun ObjectMapper.outcomeReceiptColumns(at: Instant?, team: UUID?, model: String?, attempt: String?): ObjectNode =
    createObjectNode().put("startedAt",receiptTime(at)).put("teamId",(team ?: UUID(0,0)).toString()).put("publicModel",model.orEmpty())
        .put("attemptId",attempt.orEmpty()).put("deliveredAttemptId",attempt.orEmpty()).put("delivery","delivered")
        .put("api","openai-chat").put("httpStatus",200).put("signal","onComplete")

private fun receiptTime(at: Instant?) = (at ?: Instant.EPOCH).truncatedTo(ChronoUnit.MICROS).toString()

private fun sameValue(a: JsonNode?, b: JsonNode): Boolean =
    a == b || (a != null && a.isNumber && b.isNumber && a.decimalValue().compareTo(b.decimalValue()) == 0)

private fun subtract(fact: ObjectNode, columns: ObjectNode) {
    val absent = mutableListOf<String>()
    for ((name, expected) in columns.properties()) {
        val value = fact.get(name)
        when {
            value == null -> absent += name
            sameValue(value, expected) -> fact.remove(name)
            value is ObjectNode && expected is ObjectNode -> subtract(value,expected)
        }
    }
    if (absent.isNotEmpty()) fact.putArray("_absent").also { keys -> absent.forEach(keys::add) }
}

internal fun compactReceipt(fact: ObjectNode?, columns: ObjectNode?): ObjectNode? = fact?.deepCopy()?.apply {
    remove("_digest")
    if (columns != null) {
        subtract(this,columns)
        put("_columns",true)
    }
}

internal fun expandReceipt(stored: ObjectNode, columns: ObjectNode): ObjectNode {
    if (!stored.path("_columns").asBoolean(false)) return stored
    stored.remove("_columns")
    restore(stored,columns)
    return stored
}

private fun restore(fact: ObjectNode, columns: ObjectNode) {
    val absent = fact.remove("_absent")?.values()?.mapTo(mutableSetOf()) {
        if (it.isString) it.stringValue()
        else if (it.isNull) null
        else throw JsonNodeException.from(it, "Expected a field name in the stored receipt")
    }.orEmpty()
    for ((name, expected) in columns.properties()) {
        val value = fact.get(name)
        when {
            value == null && name !in absent -> fact.set(name,expected)
            value is ObjectNode && expected is ObjectNode -> restore(value,expected)
        }
    }
}
