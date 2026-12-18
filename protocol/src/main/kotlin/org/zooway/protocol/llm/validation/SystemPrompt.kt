package org.zooway.protocol.llm.validation

import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.GeminiAction
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode

internal fun prependSystemPrompt(api: ChatApi, body: ObjectNode, prefix: String, action: String?) {
    when (api) {
        ChatApi.CHAT_COMPLETIONS -> {
            val messages = body.get("messages") as? ArrayNode ?: invalidSystem("messages")
            val first = messages.firstOrNull() as? ObjectNode
            if (first?.path("role")?.asString() in setOf("system", "developer")) {
                prependText(checkNotNull(first), "content", prefix, blocks = true)
            } else messages.insert(0, body.objectNode().put("role", "system").put("content", prefix))
        }
        ChatApi.RESPONSES -> prependText(body, "instructions", prefix, blocks = false)
        ChatApi.MESSAGES -> prependText(body, "system", prefix, blocks = true)
        ChatApi.GEMINI -> prependGeminiPrompt(body, prefix, action == GeminiAction.COUNT.wire)
        ChatApi.SYSTEM_ONE -> error("System One does not accept conversation instructions")
    }
}

private fun prependText(body: ObjectNode, name: String, prefix: String, blocks: Boolean) {
    val current = body.get(name)
    when {
        current == null || current.isNull -> body.put(name, prefix)
        current.isString -> body.put(name, prefix + "\n\n" + current.stringValue())
        current is ArrayNode && blocks -> current.insert(0, body.objectNode().put("type", "text").put("text", prefix))
        else -> invalidSystem(name)
    }
}

private fun prependGeminiPrompt(body: ObjectNode, prefix: String, count: Boolean) {
    val request = if (count) geminiCountInput(body) else body
    val field = if (request.has("system_instruction")) "system_instruction" else "systemInstruction"
    if (field == "system_instruction" && request.has("systemInstruction")) invalidSystem(field)
    val original = request.get(field)
    val instruction = when {
        original == null || original.isNull -> request.putObject(field)
        original is ObjectNode -> original
        else -> invalidSystem(field)
    }
    val parts = instruction.get("parts")
    if (parts != null && parts !is ArrayNode) invalidSystem("$field.parts")
    (parts ?: instruction.putArray("parts")).insert(0, request.objectNode().put("text", prefix))
}

private fun geminiCountInput(body: ObjectNode): ObjectNode {
    val nested = body.get("generateContentRequest") ?: body.get("generate_content_request")
    if (nested != null) return nested as? ObjectNode ?: invalidSystem("generateContentRequest")
    // Gemini accepts either bare contents or the full generation request when counting system instructions.
    // The public validation view temporarily adds model; GeminiWire supplies the real model in the nested request.
    val request = body.objectNode()
    for (name in body.propertyNames().toList()) if (name != "model") request.set(name, body.remove(name))
    body.set("generateContentRequest", request)
    return request
}

private fun invalidSystem(field: String): Nothing =
    throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid system instruction at $field")
