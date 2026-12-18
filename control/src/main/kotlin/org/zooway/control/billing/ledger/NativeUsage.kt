package org.zooway.control.billing.ledger

import org.zooway.common.billing.NativeUsageItem
import org.zooway.common.catalog.InferenceApi
import org.zooway.control.events.id
import org.zooway.control.events.string
import org.zooway.control.events.time
import java.util.UUID
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

internal val nativeEvents = NativeUsageItem.events
internal typealias NativeItem = NativeUsageItem

internal fun JsonNode.awaitingVideoResult() = string("api") == "ark-video" && string("taskStatus") == "SUCCEEDED" &&
    get("resultCount")?.let { it.isIntegralNumber && it.canConvertToInt() && it.intValue() == 1 } != true

internal fun nativeItem(event: JsonNode): NativeItem? = NativeUsageItem.identify(event.string("event"), event.string("endpointId"),
    event.id("attemptId"), event.string("api"), event.string("upstreamResponseId"), event.string("nativeTaskId"))

private val identities = listOf("providerId", "endpointId", "teamId", "publicModel", "api", "outboundModel", "providerModel", "fundedRound", "keyId")
private val terminalStates = setOf("SUCCEEDED", "FAILED", "CANCELED", "completed", "cancelled", "failed", "incomplete")
internal fun evidenceRank(event: JsonNode): Int {
    if (event.get("usageFinal")?.let { it.isBoolean && it.booleanValue() } == true) {
        return if (event.path("usage").let { it.isObject && !it.isEmpty }) 2 else 1
    }
    val status = event.string("taskStatus")
    return if (status in terminalStates || status == "UNKNOWN" || event.string("event") == "realtime_response_usage") 1 else 0
}

/** A later poll may supply a previously absent field. A differing known quantity needs an operator. */
private fun mergeFields(target: ObjectNode, source: JsonNode, names: Iterable<String>): Boolean {
    for (name in names) {
        val addition = source.get(name)?.takeUnless { it.isNull } ?: continue
        val previous = target.get(name)
        when {
            previous == null || previous.isNull -> target.set(name, addition)
            previous is ObjectNode && addition.isObject -> if (!mergeFields(previous, addition, addition.propertyNames())) return false
            previous.isNumber && addition.isNumber -> if (previous.decimalValue().compareTo(addition.decimalValue()) != 0) return false
            previous != addition -> return false
        }
    }
    return true
}

internal class NativeFacts(val billingId: String, var payload: ObjectNode, var rank: Int, val origin: ObjectNode,
                           val delivery: ObjectNode, var conflict: JsonNode?) {
    val model get() = payload.string("publicModel")
    val provider get() = payload.string("providerId")
    val team get() = payload.string("teamId")?.let { runCatching { UUID.fromString(it) }.getOrNull() }
    val started get() = origin.time("attemptStartedAt")
    val accepted get() = origin.time("gatewayStartedAt")
    val notDispatched get() = delivery.get("dispatched")?.takeIf { it.isBoolean }?.booleanValue() == false

    fun checkDispatch() {
        if (!notDispatched) return
        if (payload.string("event") in setOf("media_upstream_result", "inference_upstream_result")) dispute(payload)
        else if (delivery.string("delivery") == "delivered") dispute(delivery)
    }

    fun observe(event: JsonNode) {
        if (event.string("event") == "native_delivery") {
            collectOrigin(event)
            if (!mergeFields(delivery, event, listOf("delivery", "dispatched", "requestId", "attemptId") + identities)) dispute(event)
            if (!mergeFields(payload, delivery, identities)) dispute(event)
            return
        }
        collectOrigin(event)
        val nextRank = evidenceRank(event)
        val newer = nextRank > rank || (nextRank == rank && rank < 2
            && (payload.time("timestamp") ?: java.time.Instant.MIN) <= (event.time("timestamp") ?: java.time.Instant.MIN))
        val result = if (newer) (event as ObjectNode).deepCopy() else payload.deepCopy()
        val other = if (newer) payload else event
        if (!mergeFields(result, other, identities) || !mergeFields(result, delivery, identities)) return dispute(event)
        for (key in listOf("taskStatus", "status")) {
            val current = payload.string(key)
            val next = event.string(key)
            if (current in terminalStates && next in terminalStates && current != next) return dispute(event)
            if (current in terminalStates && next !in terminalStates) result.put(key, current)
            if (next in terminalStates) result.put(key, next)
        }
        if (rank == 2 && nextRank == 2 && !mergeFields(result, other, listOf("usage", "resultCount"))) return dispute(event)
        // Ark can report the verified video URL and the final token count in different successful polls.
        if (result.string("api") == "ark-video" && payload.string("taskStatus") == "SUCCEEDED" && event.string("taskStatus") == "SUCCEEDED"
            && !mergeFields(result, other, listOf("resultCount"))) return dispute(event)
        payload = result
        rank = maxOf(rank, nextRank)
    }

    // Query attempts have their own timestamps and IDs. Only creation and realtime turn start pin a tariff.
    private fun collectOrigin(event: JsonNode) {
        val fields = origin.objectNode()
        when {
            event.string("event") == "native_delivery" -> event.time("startedAt")?.let { fields.put("gatewayStartedAt", it.toString()) }
            event.string("event") == "realtime_response_usage" -> event.time("startedAt")?.let {
                fields.put("gatewayStartedAt", it.toString()).put("attemptStartedAt", it.toString())
            }
            event.string("operation") == "create" -> {
                event.time("startedAt")?.let { fields.put("attemptStartedAt", it.toString()) }
                event.time("gatewayStartedAt")?.let { fields.put("gatewayStartedAt", it.toString()) }
                event.get("hasInputVideo")?.let { fields.set("hasInputVideo", it) }
                event.get("webSearchRequested")?.let { fields.set("webSearchRequested", it) }
            }
            else -> return
        }
        for (name in listOf("requestId", "attemptId")) event.id(name)?.let { fields.put(name, it) }
        bindOrigin(fields)
    }

    fun bindOrigin(submission: JsonNode) {
        if (!mergeFields(origin, submission, listOf("requestId", "attemptId", "gatewayStartedAt", "attemptStartedAt",
                "hasInputVideo", "webSearchRequested"))) dispute(submission)
    }

    fun attachVideoInput() {
        if (!mergeFields(payload, origin, listOf("webSearchRequested"))) dispute(origin)
        val input = origin.get("hasInputVideo") ?: return
        val usage = payload.get("usage") as? ObjectNode ?: return
        val stated = usage.get("has_input_video")?.takeUnless { it.isNull }
        if (!input.isBoolean || stated != null && stated != input) dispute(payload)
        else usage.set("has_input_video", input)
    }

    fun bindOwner(owner: JsonNode) {
        if (!mergeFields(payload, owner, listOf("teamId", "publicModel"))) dispute(owner)
    }

    private fun dispute(event: JsonNode) {
        if (conflict == null || (event.string("teamId") != null && event.string("teamId") != payload.string("teamId"))) conflict = event
    }
}
