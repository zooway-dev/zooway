package org.zooway.protocol.llm.dialect

import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.RuntimeCatalog
import org.zooway.protocol.catalog.UpstreamEndpoint
import org.zooway.protocol.llm.sse.AnswerParts
import org.zooway.protocol.llm.transport.NativeChatClient
import org.zooway.protocol.llm.transport.NativeChatExchange
import org.zooway.protocol.llm.transport.text
import org.zooway.protocol.llm.usage.ChatUsageFormat
import org.zooway.protocol.llm.usage.ChatUsageLog
import org.zooway.protocol.llm.usage.NativeUsage
import org.zooway.protocol.llm.usage.reconcileOpenAiUsage
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

@Component
internal class OpenAiChatClient(transport: NativeChatExchange) :
    NativeChatClient("openai-chat", ChatApi.CHAT_COMPLETIONS, "/chat/completions", transport) {
    override fun compatibility(endpoint: UpstreamEndpoint) = endpoint.compat

    override fun includeUsage(request: ObjectNode, enabled: Boolean) = enabled && request.path("stream").asBoolean(false)

    override fun adapt(request: ObjectNode, includeUsage: Boolean, compat: RuntimeCatalog.Compat?) {
        if (includeUsage) request.withObjectProperty("stream_options").put("include_usage", true)
        compat?.stripFields().orEmpty().forEach(request::remove)
    }

    override fun hideUsageFrame(request: ObjectNode, endpoint: UpstreamEndpoint) =
        endpoint.compat?.hideUnrequestedUsageFrame() == true && !request.at("/stream_options/include_usage").asBoolean(false)

    override fun captureAnswer(parts: AnswerParts, kind: String?, body: ObjectNode) = parts.chat(body)

    override val sseEndMarker = "[DONE]"

    override fun isUsageOnlyEvent(name: String?, body: ObjectNode): Boolean =
        (name.isNullOrEmpty() || name == "message") && body.path("choices").let { it.isArray && it.isEmpty } &&
            body.path("usage").isObject && body.propertyNames().all(usageChunkFields::contains)

    override fun outputDelta(type: String?, body: ObjectNode) = choiceOutput(body, "delta")
    override fun outputSnapshot(type: String?, body: ObjectNode) = choiceOutput(body, "message")

    private fun choiceOutput(body: ObjectNode, field: String): String? {
        if (body.hasNonNull("error")) return null
        return buildString {
            for (choice in body.path("choices")) {
                val delta = choice.path(field)
                for (name in textFields) {
                    delta.text(name)?.let(::append)
                }
                val parts = delta.path("content")
                if (parts.isArray) for (part in parts) part.text("text")?.let(::append)
                delta.path("audio").text("data")?.let(::append)
                for (call in delta.path("tool_calls")) appendFunction(call.path("function"))
                appendFunction(delta.path("function_call"))
            }
        }
    }

    private fun StringBuilder.appendFunction(function: JsonNode) {
        function.text("name")?.let(::append)
        function.text("arguments")?.let(::append)
    }

    override fun eventObserver(record: ChatUsageLog): (String?, ObjectNode?) -> String? = { _, data ->
        data?.observe(record)
        null
    }

    override fun eventModelOwner(type: String?, body: ObjectNode, writingPublic: Boolean) = body.takeUnless(::isErrorEnvelope)

    private companion object {
        val usageChunkFields = setOf("id", "object", "created", "model", "system_fingerprint", "service_tier", "choices", "usage")
        val textFields = listOf("reasoning_content", "reasoning", "content", "refusal")
    }
}

@Component
class OpenAiChatTokenUsage : ChatUsageFormat {
    override val id = "openai-chat"
    override val overrideApi = ChatApi.CHAT_COMPLETIONS
    override fun reconcile(usage: ObjectNode?) = reconcileChatUsage(usage)
}

internal fun reconcileChatUsage(
    usage: ObjectNode?, dialect: NativeUsage = NativeUsage.Standard, cacheTtl: String? = null,
): ObjectNode = reconcileOpenAiUsage(usage, "prompt_tokens", "completion_tokens", dialect, cacheTtl)

private fun AnswerParts.chat(body: ObjectNode) {
    for ((ordinal, choice) in body.path("choices").withIndex()) {
        val path = "choices/" + choice.path("index").asInt(ordinal)
        choice.get("delta")?.let { chatMessage(path, it, false) }
        choice.get("message")?.let { chatMessage(path, it, true) }
        reason(path, choice.text("finish_reason"))
        extras(choice, path, "index", "delta", "message", "finish_reason")
    }
    extras(body, "chat", "id", "model", "object", "created", "system_fingerprint", "usage", "choices", "service_tier")
}

private fun AnswerParts.chatMessage(path: String, msg: JsonNode, snapshot: Boolean) {
    val content = msg.get("content")
    if (content?.isArray == true) {
        for ((index, item) in content.withIndex()) {
            if (item.text("type") in setOf("text", "output_text") && item.path("text").isString) {
                text("text", "$path/content/$index", item.text("text"), snapshot)
                extras(item, "$path/content/$index", "type", "text")
            } else data("content", "$path/content/$index", item)
        }
    } else if (content?.isString == true) text("text", "$path/content", content.stringValue(), snapshot)
    else data("content", "$path/content", content)
    for (field in listOf("reasoning_content", "reasoning")) {
        val value = msg.get(field)
        if (value?.isString == true) text("reasoning", "$path/$field", value.stringValue(), snapshot)
        else data("reasoning", "$path/$field", value)
    }
    text("refusal", "$path/refusal", msg.text("refusal"), snapshot)
    for ((ordinal, tool) in msg.path("tool_calls").withIndex()) {
        val toolPath = "$path/tools/" + tool.path("index").asInt(ordinal)
        text("tool_id", toolPath, tool.text("id"), snapshot)
        if (tool.text("type") != "function") data("tool_type", toolPath, tool.get("type"))
        function(toolPath, tool.path("function"), snapshot)
        extras(tool, toolPath, "index", "id", "function", "type")
    }
    msg.get("function_call")?.let { function("$path/function", it, snapshot) }
    msg.get("audio")?.let { audio ->
        for (field in listOf("data", "transcript")) text(if (field == "data") "audio" else "transcript",
            "$path/audio/$field", audio.text(field), snapshot)
        extras(audio, "$path/audio", "data", "transcript")
    }
    extras(msg, path, "role", "content", "reasoning_content", "reasoning", "refusal", "tool_calls", "function_call", "audio")
}

private fun AnswerParts.function(path: String, tool: JsonNode, snapshot: Boolean) {
    text("tool_name", path, tool.text("name"), snapshot)
    if (tool.path("arguments").isString) text("tool_arguments", path, tool.text("arguments"), snapshot)
    else data("tool_input", path, tool.get("arguments"))
    extras(tool, path, "name", "arguments")
}
