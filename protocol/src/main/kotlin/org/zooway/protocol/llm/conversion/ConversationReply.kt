package org.zooway.protocol.llm.conversion

import org.zooway.common.catalog.ChatApi
import org.zooway.protocol.transport.InvalidUpstreamResponse
import tools.jackson.core.JacksonException
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode

internal const val TRANSCRIPT_LIMIT = 8 * 1024 * 1024

internal enum class Stop { END, LIMIT, TOOLS }

internal data class Reply(val id: String, val model: String, val created: Long, val parts: List<Part>, val stop: Stop) {
    val messageId: String get() = "msg_$id"

    fun json(api: ChatApi, counts: ObjectNode?): ObjectNode {
        val body = obj()
        when (api) {
            ChatApi.CHAT_COMPLETIONS -> {
                body.put("id", id).put("object", "chat.completion").put("created", created).put("model", model)
                val choice = body.putArray("choices").addObject().put("index", 0).put("finish_reason", chatStop(stop))
                choice.set("message", chatAssistant(parts))
            }
            ChatApi.RESPONSES -> {
                body.put("id", id).put("object", "response").put("created_at", created).put("model", model)
                    .put("status", if (stop == Stop.LIMIT) "incomplete" else "completed").put("store", false).putNull("error")
                if (stop == Stop.LIMIT) body.putObject("incomplete_details").put("reason", "max_output_tokens")
                else body.putNull("incomplete_details")
                body.set("output", responseOutput())
            }
            ChatApi.MESSAGES -> {
                body.put("id", id).put("type", "message").put("role", "assistant").put("model", model)
                    .put("stop_reason", messagesStop(stop)).putNull("stop_sequence").set("content", anthropicContent(parts))
            }
            ChatApi.GEMINI -> {
                body.put("responseId", id).put("modelVersion", model)
                val candidate = body.putArray("candidates").addObject().put("index", 0)
                    .put("finishReason", if (stop == Stop.LIMIT) "MAX_TOKENS" else "STOP")
                candidate.putObject("content").put("role", "model").set("parts", geminiParts(parts))
            }
            else -> error("Unknown conversion protocol")
        }
        val usage = publicUsage(api, counts)
        if (usage != null) body.set(if (api == ChatApi.GEMINI) "usageMetadata" else "usage", usage)
        return body
    }

    fun responseOutput(): ArrayNode {
        val output = arr()
        var i = 0
        val text = parts.filterIsInstance<Part.Text>().joinToString("") { it.text }
        if (parts.any { it is Part.Text }) {
            val message = output.addObject().put("type", "message").put("role", "assistant")
                .put("id", messageId).put("status", if (stop == Stop.LIMIT) "incomplete" else "completed")
            message.putArray("content").addObject().put("type", "output_text").put("text", text).putArray("annotations")
        }
        for (call in parts.filterIsInstance<Part.Call>()) output.add(responseCall(call).put("status", "completed").put("id", "fc_${id}_${i++}"))
        return output
    }
}

internal fun chatStop(stop: Stop) = when (stop) { Stop.END -> "stop"; Stop.LIMIT -> "length"; Stop.TOOLS -> "tool_calls" }
internal fun messagesStop(stop: Stop) = when (stop) { Stop.END -> "end_turn"; Stop.LIMIT -> "max_tokens"; Stop.TOOLS -> "tool_use" }

/** Client-facing counts are projected from the provider reconciliation. The original report is retained by ChatUsageLog. */
internal fun publicUsage(api: ChatApi, counts: ObjectNode?): ObjectNode? {
    if (counts == null) return null
    val u = obj()
    val input = counts.get("inputTokens")?.takeIf { it.isIntegralNumber }
    val output = counts.get("outputTokens")?.takeIf { it.isIntegralNumber }
    val hit = counts.get("cacheHitTokens")?.takeIf { it.isIntegralNumber }
    val write = counts.get("cacheWriteTokens")?.takeIf { it.isIntegralNumber }
    val total = counts.get("totalTokens")?.takeIf { it.isIntegralNumber }
    when (api) {
        ChatApi.CHAT_COMPLETIONS, ChatApi.RESPONSES -> {
            val inputName = if (api == ChatApi.RESPONSES) "input_tokens" else "prompt_tokens"
            val outputName = if (api == ChatApi.RESPONSES) "output_tokens" else "completion_tokens"
            u.copyPresent(inputName, input)
            u.copyPresent(outputName, output)
            u.copyPresent("total_tokens", total)
            if (hit != null) u.putObject("${inputName}_details").set("cached_tokens", hit)
        }
        ChatApi.MESSAGES -> {
            // When an upstream only meters inclusive input, expose the known total as ordinary input.
            // Subtract each separately exposed bucket exactly once.
            if (input != null) {
                val ordinary = input.bigIntegerValue() - (hit?.bigIntegerValue() ?: java.math.BigInteger.ZERO) -
                    (write?.bigIntegerValue() ?: java.math.BigInteger.ZERO)
                if (ordinary.signum() >= 0) u.put("input_tokens", ordinary)
            }
            u.copyPresent("cache_read_input_tokens", hit)
            u.copyPresent("cache_creation_input_tokens", write)
            u.copyPresent("output_tokens", output)
        }
        ChatApi.GEMINI -> {
            u.copyPresent("promptTokenCount", input)
            u.copyPresent("candidatesTokenCount", output)
            u.copyPresent("cachedContentTokenCount", hit)
            u.copyPresent("totalTokenCount", total)
        }
        else -> error("Unknown conversion protocol")
    }
    return u.takeUnless { it.isEmpty }
}

internal fun nativeReply(native: ChatApi, mapper: ObjectMapper, body: ObjectNode, model: String, fallbackId: String, at: Long): Reply {
    val parts = mutableListOf<Part>()
    val reason: String?
    val id: String?
    when (native) {
        ChatApi.CHAT_COMPLETIONS -> {
            val choice = body.path("choices").singleOrNull() ?: throw InvalidUpstreamResponse()
            val message = choice.path("message")
            message.get("content")?.takeUnless { it.isNull }?.let { content ->
                if (!content.isString) throw InvalidUpstreamResponse()
                parts += Part.Text(content.stringValue())
            }
            for (call in message.path("tool_calls")) parts += chatCall(call, mapper)
            if (message.hasNonNull("refusal") || message.hasNonNull("audio")) throw InvalidUpstreamResponse()
            id = body.textOrNull("id")
            reason = choice.textOrNull("finish_reason")
        }
        ChatApi.MESSAGES -> {
            for (part in body.path("content")) parts += readMessagePart(part)
            id = body.textOrNull("id")
            reason = body.textOrNull("stop_reason")
        }
        ChatApi.RESPONSES -> {
            for (item in body.path("output")) when (item.textOrNull("type")) {
                "message" -> for (p in item.path("content")) {
                    if (p.textOrNull("type") != "output_text") throw InvalidUpstreamResponse()
                    parts += Part.Text(p.wireText("text"))
                }
                "function_call" -> parts += Part.Call(item.wireText("call_id"), item.wireText("name"), parseArgs(mapper, item.wireText("arguments")))
                "reasoning" -> Unit // Private reasoning is never inserted into the assistant's public text.
                else -> throw InvalidUpstreamResponse()
            }
            id = body.textOrNull("id")
            reason = if (body.textOrNull("status") == "incomplete") body.path("incomplete_details").textOrNull("reason")
                else body.textOrNull("status")
        }
        ChatApi.GEMINI -> {
            val candidate = body.path("candidates").singleOrNull() ?: throw InvalidUpstreamResponse()
            for ((index, part) in candidate.path("content").path("parts").withIndex()) {
                readGeminiPart(part, "call_${index + 1}")?.let(parts::add)
            }
            id = body.textOrNull("responseId")
            reason = candidate.textOrNull("finishReason")
        }
        else -> error("Unknown conversion protocol")
    }
    return Reply(id ?: fallbackId, model, at, parts, stopReason(reason, parts.any { it is Part.Call }))
}

internal fun stopReason(value: String?, hasTools: Boolean): Stop = when (value) {
    "length", "max_tokens", "MAX_TOKENS", "max_output_tokens" -> Stop.LIMIT
    "tool_calls", "tool_use" -> Stop.TOOLS
    "stop", "end_turn", "stop_sequence", "STOP", "completed" -> if (hasTools) Stop.TOOLS else Stop.END
    else -> throw InvalidUpstreamResponse()
}

internal fun JsonNode.textOrNull(field: String) = get(field)?.takeIf { it.isString }?.stringValue()
internal fun JsonNode.wireText(field: String) = textOrNull(field) ?: throw InvalidUpstreamResponse()
internal fun parseArgs(mapper: ObjectMapper, json: String): ObjectNode = try {
    mapper.readerFor(ObjectNode::class.java).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue<ObjectNode>(json)
        ?: throw InvalidUpstreamResponse()
} catch (_: JacksonException) { throw InvalidUpstreamResponse() }

private fun chatCall(item: JsonNode, mapper: ObjectMapper): Part.Call {
    if (item.textOrNull("type") != "function") throw InvalidUpstreamResponse()
    val fn = item.path("function")
    return Part.Call(item.wireText("id"), fn.wireText("name"), parseArgs(mapper, fn.wireText("arguments")))
}

internal fun readMessagePart(item: JsonNode): Part = when (item.textOrNull("type")) {
    "text" -> Part.Text(item.wireText("text"))
    "tool_use" -> Part.Call(item.wireText("id"), item.wireText("name"), item.get("input") as? ObjectNode ?: throw InvalidUpstreamResponse())
    else -> throw InvalidUpstreamResponse()
}

internal fun readGeminiPart(item: JsonNode, fallbackId: String): Part? {
    if (item.hasNonNull("thoughtSignature")) throw InvalidUpstreamResponse()
    if (item.path("thought").asBoolean(false)) return null
    if (item.has("text")) return Part.Text(item.wireText("text"))
    val fn = item.get("functionCall") ?: throw InvalidUpstreamResponse()
    return Part.Call(fn.textOrNull("id") ?: fallbackId, fn.wireText("name"), fn.get("args") as? ObjectNode ?: obj())
}
