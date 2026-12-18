package org.zooway.control.observability.ingest

import org.zooway.common.billing.RealtimeFunding
import org.zooway.control.events.counter
import org.zooway.control.events.id
import org.zooway.control.events.string
import org.zooway.control.events.uuidOrNull
import org.zooway.control.observability.invalidReport
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

internal data class StoredUsage(val pieces: ObjectNode, val expected: Int, val delivered: String, val total: Long)

internal class UsageHistory(private val mapper: ObjectMapper) {
    fun mergeRequest(events: List<JsonNode>, old: StoredUsage, actual: MutableMap<String,Long>): StoredUsage {
        val pieces = old.pieces.deepCopy()
        var expected = old.expected
        var delivered = old.delivered
        for (event in events) {
            val attempt = event.id("attemptId") ?: invalidReport("Missing usage attempt ID")
            when (event.string("event")) {
                "gateway_request_finished", "request_outcome", "native_delivery" -> {
                    val count = if (event.get("dispatched")?.asBoolean(true) == false) 0
                        else event.path("attemptCount").asInt(1)
                    if (count < 0) invalidReport("Invalid usage attempt count")
                    val winner = event.id("deliveredAttemptId").orEmpty()
                    if (expected != -1 && (expected != count || winner != delivered)) expected = -2
                    else { expected = count; delivered = winner }
                }
                "batch_usage" -> {
                    val tokens = counter(event,"totalTokens")
                    // All original custom_ids were merged under the task lock. A later conflict must
                    // invalidate a previously collected total until the operator resolves the rows.
                    val result = mapper.createObjectNode().put("status",if (tokens == null) "unknown" else "consistent")
                    tokens?.let { result.put("totalTokens",it) }
                    pieces.set(attempt,result)
                    expected = 1
                }
                "attempt_started" -> Unit
                "attempt_finished" -> merge(pieces,attempt,chatCounters(event.path("reconciliation")))
                "realtime_response_usage", "inference_upstream_result", "media_upstream_result" -> {
                    // Async job polls are keyed to their original create request by the task receiver.
                    if (event.string("operation") == "query" && !event.path("originalTaskMeter").asBoolean(false)) continue
                    val turn = event.id("upstreamResponseId")
                    val key = turn?.let { "$attempt/$it" } ?: attempt
                    val value = nativeCounters(event)
                    if (event.path("originalTaskMeter").asBoolean(false)) expected = 1
                    merge(pieces,key,value)
                    if (turn != null) {
                        val round = event.path("fundedRound").asInt(-1)
                        val a = uuidOrNull(attempt)
                        if (a != null && round > 0) actual[RealtimeFunding.holdId(a,round)] = counter(pieces.get(key),"totalTokens") ?: -1L
                    }
                }
                else -> invalidReport("Unsupported token usage event")
            }
        }
        val nativeTurns = events.any { it.string("event")=="realtime_response_usage" } || pieces.propertyNames().any { '/' in it }
        val total = if ((nativeTurns || expected==pieces.size()) && expected != -2) sum(pieces) else -1L
        return StoredUsage(pieces,expected,delivered,total)
    }

    private fun chatCounters(value: JsonNode): ObjectNode {
        val counts = mapper.createObjectNode()
        for (name in fields) counter(value,name)?.let { counts.put(name,it) }
        val complete = value.string("status")=="consistent" && fields.take(4).all { counts.has(it) } && counts.has("totalTokens")
        counts.put("status",if (complete) "consistent" else value.string("status")?.takeUnless { it=="consistent" } ?: "unknown")
        return counts
    }

    private fun nativeCounters(event: JsonNode): ObjectNode {
        val wire = event.path("usage")
        val value = wire.get("reported") ?: wire
        val input = counter(value,"input_tokens") ?: counter(value,"prompt_tokens")
        val output = counter(value,"output_tokens") ?: counter(value,"completion_tokens")
        val total = counter(value,"total_tokens") ?: when {
            input != null && output != null -> safeAdd(input,output)
            event.string("api")=="openai-embeddings" -> input
            event.string("api")=="ark-video" -> output
            else -> null
        }
        // Provider total/input already include cache, audio and other modality breakdowns.
        val result = mapper.createObjectNode()
        input?.let { result.put("inputTokens",it) }
        output?.let { result.put("outputTokens",it) }
        total?.let { result.put("totalTokens",it) }
        val hit = counter(value.get("input_token_details"),"cached_tokens") ?: counter(value.get("prompt_tokens_details"),"cached_tokens")
        hit?.let { result.put("cacheHitTokens",it) }
        val invalid = hit!=null && input!=null && hit>input ||
            input!=null && output!=null && total!=null && safeAdd(input,output)!=total
        val status = when {
            invalid -> "inconsistent"
            total!=null && event.path("usageFinal").asBoolean(false) -> "consistent"
            else -> "unknown"
        }
        result.put("status",status)
        return result
    }

    private fun merge(pieces: ObjectNode, key: String, incoming: ObjectNode) {
        val old = pieces.get(key) as? ObjectNode
        if (old == null) { pieces.set(key,incoming); return }
        if (old.string("status")=="conflict" || old==incoming) return
        val beforeKnown = old.string("status")=="consistent"
        val afterKnown = incoming.string("status")=="consistent"
        if (beforeKnown && !afterKnown) return
        if (!beforeKnown) { pieces.set(key,incoming); return }
        for (field in fields) {
            val before = counter(old,field)
            val after = counter(incoming,field) ?: continue
            if (before != null && before!=after) { old.put("status","conflict"); return }
            old.put(field,after)
        }
        old.put("status", incoming.string("status"))
    }

    private fun sum(pieces: ObjectNode): Long {
        var sum = 0L
        for (piece in pieces) {
            if (piece.string("status")!="consistent") return -1
            val n = counter(piece,"totalTokens") ?: return -1
            sum = safeAdd(sum,n) ?: return -1
        }
        return sum
    }

    private fun safeAdd(a: Long, b: Long): Long? = if (a > Long.MAX_VALUE-b) null else a+b

    companion object {
        private val fields = listOf("inputTokens","cacheHitTokens","cacheMissTokens","outputTokens","cacheWriteTokens","cacheWrite1hTokens","totalTokens")
    }
}
