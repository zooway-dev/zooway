package org.zooway.protocol.llm.dialect

import org.zooway.common.catalog.ChatApi
import org.zooway.protocol.catalog.UpstreamEndpoint
import org.zooway.protocol.llm.sse.AnswerParts
import org.zooway.protocol.llm.transport.NativeChatClient
import org.zooway.protocol.llm.transport.NativeChatExchange
import org.zooway.protocol.llm.transport.StatefulReference
import org.zooway.protocol.llm.transport.text
import org.zooway.protocol.llm.usage.ChatUsageLog
import org.zooway.protocol.transport.STANDARD_MESSAGES_VERSION
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

@Component
internal class AnthropicMessagesClient(transport: NativeChatExchange) :
    NativeChatClient("anthropic-messages", ChatApi.MESSAGES, "/v1/messages", transport) {
    override fun supportsPrepaidHeaders(endpoint: UpstreamEndpoint) =
        endpoint.upstreamHeaders.absentOrFixed("anthropic-beta") &&
            endpoint.upstreamHeaders.absentOrFixed("anthropic-version", STANDARD_MESSAGES_VERSION)

    override fun errorBody(status: HttpStatus, requestId: String?, message: String, stateful: StatefulReference?): Map<String, Any> {
        val type = when (status) {
            HttpStatus.CONTENT_TOO_LARGE -> "request_too_large"
            HttpStatus.GATEWAY_TIMEOUT -> "timeout_error"
            else -> if (status.is4xxClientError) "invalid_request_error" else "api_error"
        }
        return buildMap {
            put("type", "error")
            put("error", mapOf("message" to message, "type" to type))
            if (requestId != null) put("request_id", requestId)
        }
    }

    override fun captureAnswer(parts: AnswerParts, kind: String?, body: ObjectNode) = parts.message(kind, body)

    override fun outputDelta(type: String?, body: ObjectNode): String? {
        val block = when (type) {
            "content_block_delta" -> body.path("delta")
            "content_block_start" -> body.path("content_block")
            else -> return null
        }
        return when (block.text("type")) {
            "text", "text_delta" -> block.text("text")
            "thinking", "thinking_delta" -> block.text("thinking")
            "redacted_thinking" -> block.text("data")
            "input_json_delta" -> block.text("partial_json")
            "tool_use", "server_tool_use" -> block.text("name")
            else -> null
        }
    }

    override fun outputSnapshot(type: String?, body: ObjectNode): String? {
        if (type != "message_start") return null
        return buildString {
            for (block in body.path("message").path("content")) {
                (block.text("text") ?: block.text("thinking") ?: block.text("name"))?.let(::append)
            }
        }
    }

    override fun setProtocolHeaders(outgoing: HttpHeaders, incoming: HttpHeaders) {
        outgoing.set("anthropic-version", incoming.getFirst("anthropic-version") ?: STANDARD_MESSAGES_VERSION)
        incoming["anthropic-beta"]?.let { outgoing.addAll("anthropic-beta", it) }
    }

    override fun isErrorEnvelope(reply: ObjectNode) = reply.text("type") == "error"

    override fun observeJson(reply: ObjectNode?, record: ChatUsageLog): String {
        reply?.observe(record)
        return if (reply?.text("type") == "error") "upstream_error" else "complete"
    }

    override fun eventObserver(record: ChatUsageLog): (String?, ObjectNode?) -> String? {
        var usage: ObjectNode? = null
        var sawOutputDelta = false
        return { kind, event ->
            when (kind) {
                "message_start" -> {
                    val message = event?.get("message") as? ObjectNode
                    usage = message?.rawUsage()
                    message?.observe(record, finalUsage = false)
                    null
                }
                "message_delta" -> {
                    event?.rawUsage()?.let { delta ->
                        usage = mergeUsage(usage, delta)
                        val hasOutput = delta.hasNonNull("output_tokens")
                        sawOutputDelta = sawOutputDelta || hasOutput
                        record.observe(null, usage, finalUsage = hasOutput && event.path("delta").hasNonNull("stop_reason"),
                            serviceTier = event.reportedTier() ?: delta.reportedTier())
                    }
                    null
                }
                "message_stop" -> {
                    if (sawOutputDelta) record.observe(null, usage)
                    "done"
                }
                "error" -> "upstream_error"
                else -> null
            }
        }
    }

    override fun eventModelOwner(type: String?, body: ObjectNode, writingPublic: Boolean): ObjectNode? =
        if (type == "message_start") body.modelContainer("message", writingPublic) else null

    private fun mergeUsage(previous: ObjectNode?, delta: ObjectNode): ObjectNode {
        if (previous == null) return delta
        return previous.deepCopy().apply {
            for ((key, value) in delta.properties()) {
                if (!value.isNull || !has(key)) set(key, value)
            }
        }
    }
}

private fun AnswerParts.message(event: String?, body: ObjectNode) {
    val path = "content/" + body.path("index").asInt(0)
    when (event) {
        "message_start" -> {
            val msg = body.path("message")
            msg.path("content").forEachIndexed { i, block -> anthropicBlock("content/$i", block) }
            reason("message", msg.text("stop_reason"))
            extras(msg, "message", "id", "type", "role", "model", "content", "stop_reason", "usage")
            extras(body, event, "type", "message")
        }
        "message_delta" -> {
            reason("message", body.path("delta").text("stop_reason"))
            extras(body.get("delta"), event, "stop_reason")
            extras(body, event, "type", "delta", "usage")
        }
        "content_block_start", "content_block_delta" -> {
            val field = if (event == "content_block_start") "content_block" else "delta"
            anthropicBlock(path, body.path(field))
            extras(body, path, "type", "index", field)
        }
        "message_stop", "content_block_stop", "ping" -> extras(body, event, "type", "index")
        else -> data("native", event.orEmpty(), body)
    }
}

private fun AnswerParts.anthropicBlock(path: String, block: JsonNode) {
    val field = when (block.text("type")) {
        "text", "text_delta" -> "text" to "text"
        "thinking", "thinking_delta" -> "reasoning" to "thinking"
        "redacted_thinking" -> "redacted_reasoning" to "data"
        "signature_delta" -> "signature" to "signature"
        "input_json_delta" -> "tool_arguments" to "partial_json"
        "tool_use", "server_tool_use" -> {
            text("tool_name", path, block.text("name"))
            text("tool_id", path, block.text("id"))
            val input = block.get("input")
            if (input != null && (!input.isObject || !input.isEmpty)) data("tool_input", path, input)
            extras(block, path, "type", "id", "name", "input")
            return
        }
        else -> { data("content", path, block); return }
    }
    text(field.first, path, block.text(field.second))
    extras(block, path, "type", field.second)
}
