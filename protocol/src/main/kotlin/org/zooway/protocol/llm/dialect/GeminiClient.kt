package org.zooway.protocol.llm.dialect

import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.GeminiAction
import org.zooway.protocol.llm.sse.AnswerParts
import org.zooway.protocol.llm.transport.NativeChatClient
import org.zooway.protocol.llm.transport.NativeChatExchange
import org.zooway.protocol.llm.transport.StatefulReference
import org.zooway.protocol.llm.transport.text
import org.zooway.protocol.llm.usage.ChatUsageFormat
import org.zooway.protocol.llm.usage.ChatUsageLog
import org.zooway.protocol.llm.usage.TokenReconciliation
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

@Component
internal class GeminiClient(transport: NativeChatExchange) : NativeChatClient("google-gemini", ChatApi.GEMINI, "", transport) {
    override fun requestModel(request: ObjectNode, publicModel: String?) = publicModel

    override fun errorBody(status: HttpStatus, requestId: String?, message: String, stateful: StatefulReference?) =
        mapOf("error" to mapOf("message" to message, "code" to status.value(), "status" to GeminiAction.errorStatus(status.value())))

    override fun captureAnswer(parts: AnswerParts, kind: String?, body: ObjectNode) = parts.gemini(body)

    override val maxEventBytes = 8 * 1024 * 1024
    override fun eventModelOwner(type: String?, body: ObjectNode, writingPublic: Boolean) = body
    override fun expose(body: ObjectNode, publicModel: String?): Boolean {
        if (publicModel == null || !body.has("modelVersion") || body.text("modelVersion") == publicModel) return false
        body.put("modelVersion", publicModel)
        return true
    }

    override fun outputDelta(type: String?, body: ObjectNode): String? = buildString {
        for (candidate in body.path("candidates")) {
            for (part in candidate.path("content").path("parts")) {
                part.text("text")?.let(::append)
                part.path("inlineData").text("data")?.let(::append)
                part.path("functionCall").text("name")?.let(::append)
                part.path("executableCode").text("code")?.let(::append)
            }
        }
    }

    override fun observeJson(reply: ObjectNode?, record: ChatUsageLog): String {
        if (reply != null) record.observe(reply.text("responseId"), reply.get("usageMetadata") as? ObjectNode,
            reportedModel = reply.text("modelVersion"))
        return if (reply?.hasNonNull("error") == true) "upstream_error" else "complete"
    }

    override fun eventObserver(record: ChatUsageLog): (String?, ObjectNode?) -> String? {
        var finished = false
        var usage: ObjectNode? = null
        return { _, body ->
            if (body != null) {
                finished = finished || body.path("candidates").any { it.hasNonNull("finishReason") } || body.path("promptFeedback").hasNonNull("blockReason")
                (body.get("usageMetadata") as? ObjectNode)?.let { usage = it }
                record.observe(body.text("responseId"), usage, finished, reportedModel = body.text("modelVersion"))
            }
            // A provider may send its final cumulative usage in a separate event after finishReason.
            if (body?.hasNonNull("error") == true) "upstream_error" else null
        }
    }
}

@Component
internal class GeminiUsage : ChatUsageFormat {
    override val id = "google-gemini"
    override val overrideApi = ChatApi.GEMINI

    override fun reconcile(usage: ObjectNode?): ObjectNode = with(TokenReconciliation(usage)) {
        val prompt = counter("promptTokenCount")
        val tool = counter("toolUsePromptTokenCount")
        val candidate = counter("candidatesTokenCount")
        val thought = counter("thoughtsTokenCount")
        val cached = counter("cachedContentTokenCount")
        val reportedTotal = counter("totalTokenCount")
        fun sum(left: Long?, right: Long?): Long? {
            if (left == null) return null
            if (right == null) return left
            return try { Math.addExact(left, right) } catch (_: ArithmeticException) {
                issues.add("Token count exceeds the signed 64-bit limit"); null
            }
        }
        val input = sum(prompt, tool)
        val output = sum(candidate, thought)
        if (cached != null && prompt != null && cached > prompt) issues.add("Cached input exceeds prompt tokens")
        val total = sum(input, output)
        if (input != null && output != null && reportedTotal != null && total != reportedTotal)
            issues.add("Reported total disagrees with prompt, tool, candidate and thinking counts")
        val miss = if (issues.isEmpty && input != null && cached != null) input - cached else null
        cacheFields(null)
        finish(input, cached, miss, output, reportedTotal).put("reasoningTokens", thought).put("toolUsePromptTokens", tool)
    }
}

private fun AnswerParts.gemini(body: ObjectNode) {
    for ((ordinal, candidate) in body.path("candidates").withIndex()) {
        val path = "candidates/" + candidate.path("index").asInt(ordinal)
        for (part in candidate.path("content").path("parts")) {
            val type = if (part.path("thought").asBoolean(false)) "reasoning" else "text"
            if (part.path("text").isString) {
                newRun(path, keep = type)
                text(type, path, part.text("text"))
            } else newRun(path)
            if (part.hasNonNull("functionCall")) data("tool_call", path, part.get("functionCall"))
            if (part.hasNonNull("inlineData")) data("media", path, part.get("inlineData"))
            if (part.hasNonNull("executableCode")) data("code", path, part.get("executableCode"))
            if (part.hasNonNull("codeExecutionResult")) data("code_result", path, part.get("codeExecutionResult"))
            if (part.hasNonNull("fileData")) data("media", path, part.get("fileData"))
            extras(part, path, "text", "thought", "functionCall", "inlineData", "executableCode", "codeExecutionResult", "fileData")
        }
        reason(path, candidate.text("finishReason"))
        extras(candidate.get("content"), path, "role", "parts")
        extras(candidate, path, "index", "content", "finishReason")
    }
    extras(body, "gemini", "candidates", "usageMetadata", "modelVersion", "responseId", "createTime")
}
