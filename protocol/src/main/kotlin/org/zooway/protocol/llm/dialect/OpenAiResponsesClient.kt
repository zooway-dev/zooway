package org.zooway.protocol.llm.dialect

import org.zooway.common.catalog.ChatApi
import org.zooway.protocol.llm.sse.AnswerParts
import org.zooway.protocol.llm.transport.NativeChatClient
import org.zooway.protocol.llm.transport.NativeChatExchange
import org.zooway.protocol.llm.transport.StatefulReference
import org.zooway.protocol.llm.transport.text
import org.zooway.protocol.llm.usage.ChatUsageFormat
import org.zooway.protocol.llm.usage.ChatUsageLog
import org.zooway.protocol.llm.usage.NativeUsage
import org.zooway.protocol.llm.usage.reconcileOpenAiUsage
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

@Component
internal class OpenAiResponsesClient(transport: NativeChatExchange) :
    NativeChatClient("openai-responses", ChatApi.RESPONSES, "/responses", transport) {
    override val supportsMeteredSearch = true

    override fun errorBody(status: HttpStatus, requestId: String?, message: String, stateful: StatefulReference?): Map<String, Any> {
        val type = if (status.is4xxClientError) "invalid_request_error" else "server_error"
        return mapOf("error" to buildMap {
            put("message", message)
            put("type", type)
            if (stateful != null) {
                put("code", stateful.code)
                put("param", stateful.param)
            }
        })
    }

    override fun captureAnswer(parts: AnswerParts, kind: String?, body: ObjectNode) = parts.response(kind, body)

    override val maxEventBytes = 8 * 1024 * 1024

    override fun outputDelta(type: String?, body: ObjectNode): String? = when (type) {
        "response.output_text.delta", "response.refusal.delta", "response.reasoning_text.delta",
        "response.reasoning_summary_text.delta", "response.function_call_arguments.delta",
        "response.custom_tool_call_input.delta", "response.output_audio.delta", "response.audio.delta",
        "response.audio_transcript.delta", "response.output_audio_transcript.delta", "response.code_interpreter_call_code.delta" -> body.text("delta")
        "response.output_item.added" -> body.path("item").takeIf { it.text("type") in toolTypes }?.text("name")
        else -> null
    }

    override fun outputSnapshot(type: String?, body: ObjectNode): String? = when (type) {
        "response.output_text.done", "response.reasoning_text.done", "response.reasoning_summary_text.done" -> body.text("text")
        "response.refusal.done" -> body.text("refusal")
        "response.function_call_arguments.done" -> body.text("arguments")
        "response.custom_tool_call_input.done" -> body.text("input")
        "response.content_part.added", "response.content_part.done", "response.reasoning_summary_part.done",
        "response.reasoning_summary_part.added" -> body.path("part").let { it.text("text") ?: it.text("refusal") }
        "response.output_item.added", "response.output_item.done" -> buildString { appendItem(body.path("item")) }
        "response.created", "response.in_progress", "response.completed", "response.incomplete" ->
            buildString { for (item in body.path("response").path("output")) appendItem(item) }
        else -> null
    }

    private fun StringBuilder.appendItem(item: JsonNode) {
        item.text("arguments")?.let(::append)
        for (part in item.path("content")) (part.text("text") ?: part.text("refusal"))?.let(::append)
        for (part in item.path("summary")) part.text("text")?.let(::append)
    }

    override fun isErrorEnvelope(reply: ObjectNode) = super.isErrorEnvelope(reply) && reply.text("object") != "response"

    override fun errorContainer(type: String?, envelope: ObjectNode): ObjectNode =
        if (type == "response.failed") envelope.putObject("response").put("status", "failed") else envelope

    override fun observeJson(reply: ObjectNode?, record: ChatUsageLog): String {
        val status = reply?.text("status")
        reply?.path("output")?.forEach { observeSearch(it, record) }
        reply?.observe(record, finalUsage = status != "queued" && status != "in_progress")
        return when (status) {
            "failed" -> "upstream_error"
            "incomplete", "cancelled", "queued", "in_progress" -> status
            else -> "complete"
        }
    }

    override fun eventObserver(record: ChatUsageLog): (String?, ObjectNode?) -> String? = { kind, data ->
        val reason = when (kind) {
            "response.completed" -> "done"
            "response.incomplete" -> "incomplete"
            "response.failed", "error" -> "upstream_error"
            else -> null
        }
        if (kind == "response.output_item.done" && data != null) observeSearch(data.path("item"), record)
        if (data != null) eventModelOwner(kind, data)?.let { owner ->
            if (reason != null) owner.path("output").forEach { observeSearch(it, record) }
            owner.observe(record, finalUsage = reason != null)
        }
        reason
    }

    // The x_tools count may indicate intent even when no result was returned. SSE can repeat an item in the final output.
    private fun observeSearch(item: JsonNode, record: ChatUsageLog) {
        if (item.text("type") != "web_search_call" || item.text("status") != "completed") return
        val id = item.text("id")?.takeIf(String::isNotBlank) ?: return
        val action = item.path("action")
        if (action.text("type") == "search" && action.path("sources").any { !it.text("url").isNullOrBlank() })
            record.completedSearch(id)
    }

    override fun eventModelOwner(type: String?, body: ObjectNode, writingPublic: Boolean): ObjectNode? = when (type) {
        "response.created", "response.queued", "response.in_progress", "response.completed", "response.incomplete",
        "response.failed", "response.cancelled" -> body.modelContainer("response", writingPublic)
        null -> (body.get("response") as? ObjectNode)?.takeIf { it.text("object") == "response" }
        else -> null
    }

    private companion object {
        val toolTypes = setOf("function_call", "custom_tool_call")
    }
}

@Component
class OpenAiResponsesTokenUsage : ChatUsageFormat {
    override val id = "openai-responses"
    override val overrideApi = ChatApi.RESPONSES
    override fun reconcile(usage: ObjectNode?) = reconcileResponsesUsage(usage)
}

internal fun reconcileResponsesUsage(
    usage: ObjectNode?, dialect: NativeUsage = NativeUsage.Standard, cacheTtl: String? = null,
): ObjectNode = reconcileOpenAiUsage(usage, "input_tokens", "output_tokens", dialect, cacheTtl)

private val responseValues = mapOf(
    "output_text" to ("text" to "text"), "reasoning_text" to ("reasoning" to "text"),
    "reasoning_summary_text" to ("reasoning_summary" to "text"), "refusal" to ("refusal" to "refusal"),
    "function_call_arguments" to ("tool_arguments" to "arguments"), "custom_tool_call_input" to ("tool_input" to "input"),
    "audio" to ("audio" to "audio"), "output_audio" to ("audio" to "audio"),
    "audio_transcript" to ("transcript" to "transcript"), "output_audio_transcript" to ("transcript" to "transcript"),
    "code_interpreter_call_code" to ("code" to "code"),
)

private fun AnswerParts.response(event: String?, body: ObjectNode) {
    val item = "output/" + body.path("output_index").asInt(0)
    val content = "$item/content/" + body.path("content_index").asInt(0)
    val summary = "$item/summary/" + body.path("summary_index").asInt(0)
    text("item_id", item, body.text("item_id"), true)
    val kind = event.orEmpty().removePrefix("response.")
    val field = responseValues[kind.substringBeforeLast('.')]
    if (field != null && (kind.endsWith(".delta") || kind.endsWith(".done"))) {
        val done = kind.endsWith(".done")
        val key = if (done) field.second else "delta"
        val path = when (field.first) {
            "reasoning_summary" -> summary
            "tool_arguments", "tool_input", "code" -> item
            else -> content
        }
        text(field.first, path, body.text(key), done)
        extras(body, path, "type", "item_id", "output_index", "content_index", "summary_index", "sequence_number", key)
        return
    }
    when (kind) {
        "output_item.added", "output_item.done" -> {
            responseItem(item, body.path("item"))
            extras(body, item, "type", "sequence_number", "output_index", "item")
        }
        "content_part.added", "content_part.done", "reasoning_summary_part.added", "reasoning_summary_part.done" -> {
            val isSummary = kind.startsWith("reasoning_summary")
            responsePart(if (isSummary) summary else content, body.path("part"), isSummary)
            extras(body, item, "type", "sequence_number", "output_index", "item_id", "content_index", "summary_index", "part")
        }
        "created", "queued", "in_progress", "completed", "incomplete", "failed", "cancelled" -> {
            val reply = body.path("response")
            reply.path("output").forEachIndexed { i, value -> responseItem("output/$i", value) }
            if (kind in setOf("completed", "incomplete", "failed", "cancelled"))
                reason("response", reply.path("incomplete_details").text("reason") ?: reply.text("status") ?: kind)
            extras(reply, "response", "output", "usage", "id", "object", "created_at", "model", "status")
            extras(body, event.orEmpty(), "type", "sequence_number", "response")
        }
        else -> data("native", event.orEmpty(), body)
    }
}

private fun AnswerParts.responseItem(path: String, item: JsonNode) {
    text("item_id", path, item.text("id"), true)
    when (item.text("type")) {
        "message", "reasoning" -> {
            val reasoning = item.text("type") == "reasoning"
            item.path("content").forEachIndexed { i, p -> responsePart("$path/content/$i", p, false, reasoning) }
            item.path("summary").forEachIndexed { i, p -> responsePart("$path/summary/$i", p, true) }
            extras(item, path, "id", "type", "role", "content", "summary", "status")
        }
        "function_call", "custom_tool_call" -> {
            text("tool_name", path, item.text("name"), true)
            text("tool_id", path, item.text("call_id") ?: item.text("id"), true)
            text("tool_arguments", path, item.text("arguments"), true)
            text("tool_input", path, item.text("input"), true)
            extras(item, path, "id", "type", "name", "call_id", "arguments", "input", "status")
        }
        else -> data("content", path, item)
    }
}

private fun AnswerParts.responsePart(path: String, part: JsonNode, summary: Boolean, reasoning: Boolean = false) {
    val type = when (part.text("type")) {
        "summary_text" -> "reasoning_summary"
        "reasoning_text" -> "reasoning"
        "output_text", "text" -> if (summary) "reasoning_summary" else if (reasoning) "reasoning" else "text"
        "refusal" -> "refusal"
        else -> { data("content", path, part); return }
    }
    val field = if (type == "refusal") "refusal" else "text"
    text(type, path, part.text(field), true)
    extras(part, path, "type", field)
}
