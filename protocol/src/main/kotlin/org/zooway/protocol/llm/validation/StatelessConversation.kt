package org.zooway.protocol.llm.validation

import org.zooway.common.catalog.ChatApi
import org.zooway.protocol.llm.transport.StatefulReference
import java.net.URI
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

/** Every turn may be routed to a different endpoint. A client can replay the complete transcript there. */
internal fun ChatApi.prepareStateless(body: ObjectNode) {
    when (this) {
        ChatApi.RESPONSES -> {
            if (body.hasNonNull("previous_response_id")) throw StatefulReference("previous_response_id", "previous_response_not_found",
                "Previous response not found. Omit previous_response_id and resend the complete input history.")
            if (body.hasNonNull("conversation")) unsupported("conversation")
            if (body.path("background").isBoolean && body.path("background").booleanValue()) unsupported("background")
            if (body.path("prompt").hasNonNull("id")) unsupported("prompt.id")
            for ((i, item) in body.path("input").withIndex()) responseItem(item, i)
            responseTools(body.path("tools"))
            val store = body.get("store")
            if (store != null && !store.isNull && !store.isBoolean)
                throw StatefulReference("store", "invalid_value", "Expected a boolean for store.")
            body.put("store", false)
        }
        ChatApi.MESSAGES -> {
            val container = body.get("container")
            if (container != null && (container.isString || container.hasNonNull("id"))) unsupported("container")
            if (body.hasNonNull("session_id")) unsupported("session_id")
            if (body.hasNonNull("session")) unsupported("session")
            for (message in body.path("messages")) for (part in message.path("content")) {
                messageFile(part)
                if (part.path("type").asString("") == "tool_result" && part.path("content").isArray)
                    part.path("content").forEach(::messageFile)
            }
        }
        ChatApi.CHAT_COMPLETIONS -> for (message in body.path("messages")) {
            if (message.path("role").asString("") == "assistant" && message.path("audio").hasNonNull("id"))
                unsupported("messages[].audio.id")
            for (part in message.path("content")) {
                if (part.path("type").asString("") == "file" && (part.hasNonNull("file_id") || part.path("file").hasNonNull("file_id")))
                    unsupported("messages[].content[].file_id")
            }
        }
        ChatApi.GEMINI -> {
            geminiInputs(body)
            for (field in listOf("generateContentRequest", "generate_content_request")) body.get(field)?.let(::geminiInputs)
        }
        else -> Unit
    }
}

private fun responseItem(item: JsonNode, index: Int) {
    val type = item.path("type").asString("")
    if (type == "item_reference" || item.hasNonNull("id") && item.size() == 1) unsupported("input[$index]")
    val data = when (type) {
        "", "message" -> item.path("content")
        "function_call_output", "custom_tool_call_output", "computer_call_output" -> item.path("output")
        else -> return
    }
    if (data.isArray) data.forEach(::responsePart) else responsePart(data)
}

private fun responsePart(part: JsonNode) {
    if (part.hasNonNull("file_id") && part.path("type").asString("") in setOf("input_file", "input_image", "computer_screenshot"))
        unsupported("input[].file_id")
}

private fun responseTools(tools: JsonNode) {
    for (tool in tools) when (tool.path("type").asString("")) {
        "file_search" -> if (!tool.path("vector_store_ids").isEmpty) unsupported("tools[].vector_store_ids")
        "code_interpreter" -> {
            val container = tool.path("container")
            if (container.isString && container.stringValue() != "auto" || !container.path("file_ids").isEmpty)
                unsupported("tools[].container")
        }
        "namespace" -> responseTools(tool.path("tools"))
    }
}

private fun messageFile(part: JsonNode) {
    when (part.path("type").asString("")) {
        "document", "image" -> {
            val source = part.path("source")
            if (source.hasNonNull("file_id")) unsupported("messages[].content[].source.file_id")
            if (source.path("type").asString("") == "content" && source.path("content").any {
                    it.path("type").asString("") == "image" && it.path("source").hasNonNull("file_id")
                }) unsupported("messages[].content[].source.content[].source.file_id")
        }
        "container_upload" -> if (part.hasNonNull("file_id")) unsupported("messages[].content[].file_id")
    }
}

private fun geminiInputs(request: JsonNode) {
    for (field in listOf("cachedContent", "cached_content")) if (request.hasNonNull(field)) unsupported(field)
    for (content in request.path("contents")) geminiParts(content)
    for (field in listOf("systemInstruction", "system_instruction")) request.get(field)?.let(::geminiParts)
}

private fun geminiParts(content: JsonNode) {
    for (part in content.path("parts")) {
        geminiFile(part)
        for (name in listOf("functionResponse", "function_response")) part.get(name)?.path("parts")?.forEach(::geminiFile)
    }
}

private fun geminiFile(part: JsonNode) {
    for (field in listOf("fileData", "file_data")) {
        val file = part.get(field) ?: continue
        for (uriName in listOf("fileUri", "file_uri")) {
            val value = file.get(uriName)?.takeIf { it.isString }?.stringValue() ?: continue
            if (geminiUploadedFile(value)) unsupported("parts[].$field.$uriName")
        }
    }
}

private fun geminiUploadedFile(value: String): Boolean {
    if (value.startsWith("files/")) return true
    val uri = try { URI(value) } catch (_: java.net.URISyntaxException) { return false }
    if (!"generativelanguage.googleapis.com".equals(uri.host, ignoreCase = true)) return false
    val path = uri.normalize().path ?: return false
    return path.startsWith("/v1beta/files/") || path.startsWith("/v1/files/") || path.startsWith("/v1alpha/files/")
}

private fun unsupported(param: String): Nothing = throw StatefulReference(param, "stateful_not_supported",
    "This gateway serves stateless turns. Omit $param and resend the complete conversation history.")
