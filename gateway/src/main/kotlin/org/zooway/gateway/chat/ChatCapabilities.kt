package org.zooway.gateway.chat

import org.zooway.common.catalog.ChatApi
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken

private val externalInputFields = setOf("previous_response_id", "conversation", "web_search_options", "file_ids", "attachments",
    "retrieval", "cachedContent", "cached_content", "fileData", "grounding", "store_references", "file_search", "data_sources",
    "enable_search", "web_search", "mcp_servers")

/** Inspect protocol structural fields while the request is scanned once. Text, tool arguments and binary strings stay unread. */
internal fun requiredFeatures(api: ChatApi, field: String, input: JsonParser, webSearch: () -> Unit, externalInput: () -> Unit): Set<String>? {
    val capabilities = mutableSetOf<String>()
    when {
        field in externalInputFields -> {
            when (input.currentToken()) {
                JsonToken.VALUE_NULL, JsonToken.VALUE_FALSE -> Unit
                JsonToken.START_ARRAY -> if (input.nonEmptyArray()) externalInput()
                else -> externalInput()
            }
            return null
        }
        field == "tools" -> {
            val present = input.nonEmptyArray { if (!input.clientTool(api, webSearch)) externalInput() }
            if (present) capabilities.add("tools")
        }
        field == "messages" && api in listOf(ChatApi.MESSAGES, ChatApi.CHAT_COMPLETIONS, ChatApi.SYSTEM_ONE) ->
            scanBlocks(input, capabilities, "message", api, externalInput)
        field == "input" && api == ChatApi.RESPONSES -> scanBlocks(input, capabilities, "input", api, externalInput)
        field == "contents" && api == ChatApi.GEMINI -> scanBlocks(input, capabilities, "message", api, externalInput)
        field == "system" && api == ChatApi.MESSAGES || field == "instructions" && api == ChatApi.RESPONSES ||
            api == ChatApi.GEMINI && (field == "systemInstruction" || field == "system_instruction") -> {
            if (field != "system_instruction" && input.currentToken() != JsonToken.VALUE_NULL) capabilities.add("systemInstruction")
            when (input.currentToken()) {
                JsonToken.START_ARRAY -> scanBlocks(input, null, "part", api, externalInput)
                JsonToken.START_OBJECT -> scanBlock(input, null, "message", api, externalInput)
                else -> Unit
            }
        }
        field == "reasoning_effort" && api == ChatApi.CHAT_COMPLETIONS || field == "reasoning" && api == ChatApi.RESPONSES ||
            field == "thinking" && api == ChatApi.MESSAGES -> if (input.thinkingEnabled()) capabilities.add("thinking")
        field == "response_format" && api == ChatApi.CHAT_COMPLETIONS -> if (schemaFormat(input)) capabilities.add("structuredOutput")
        field == "text" && api == ChatApi.RESPONSES || field == "output_config" && api == ChatApi.MESSAGES ->
            input.fields { name -> if (name == "format" && schemaFormat(input)) capabilities.add("structuredOutput") }
        else -> return null
    }
    return capabilities
}

// Only inspect the declaration envelope. A file or search parameter in a caller's schema
// is ordinary input, whereas a hosted tool can fetch more content after admission.
private fun JsonParser.clientTool(api: ChatApi, webSearch: (() -> Unit)? = null): Boolean {
    var type: String? = null
    var inputSchema = false
    var localNamespace = false
    var declarations = false
    var otherGeminiTool = false
    fields { name ->
        when {
            api == ChatApi.GEMINI -> {
                if (name == "functionDeclarations" || name == "function_declarations") declarations = currentToken() == JsonToken.START_ARRAY
                else if (currentToken() != JsonToken.VALUE_NULL) otherGeminiTool = true
            }
            api == ChatApi.RESPONSES && name == "tools" -> {
                localNamespace = currentToken() == JsonToken.START_ARRAY
                nonEmptyArray { if (!clientTool(api)) localNamespace = false }
            }
            name == "type" && currentToken() == JsonToken.VALUE_STRING -> type = getString()
            name == "input_schema" -> inputSchema = currentToken() == JsonToken.START_OBJECT
        }
    }
    if (api == ChatApi.RESPONSES && type == "web_search") webSearch?.invoke()
    return when (api) {
        ChatApi.CHAT_COMPLETIONS -> type == "function" || type == "custom"
        ChatApi.RESPONSES -> type == "function" || type == "custom" || type == "namespace" && localNamespace
        ChatApi.MESSAGES -> inputSchema && (type == null || type == "custom")
        ChatApi.GEMINI -> declarations && !otherGeminiTool
        ChatApi.SYSTEM_ONE -> false
    }
}

private inline fun JsonParser.nonEmptyArray(visit: () -> Unit = {}): Boolean {
    if (currentToken() != JsonToken.START_ARRAY) return false
    var found = false
    while (nextToken() != JsonToken.END_ARRAY) {
        found = true
        visit()
        skipChildren()
    }
    return found
}

private inline fun JsonParser.fields(read: (String) -> Unit) {
    if (currentToken() != JsonToken.START_OBJECT) return
    while (nextToken() == JsonToken.PROPERTY_NAME) {
        val name = currentName()
        nextToken()
        read(name)
        skipChildren()
    }
}

private fun schemaFormat(input: JsonParser): Boolean {
    var schema = false
    input.fields { name -> if (name == "type") schema = input.currentToken() == JsonToken.VALUE_STRING && input.getString() == "json_schema" }
    return schema
}

internal fun JsonParser.thinkingEnabled(): Boolean {
    if (currentToken() == JsonToken.VALUE_STRING) return getString() != "none"
    if (currentToken() != JsonToken.START_OBJECT) return false
    var enabled = true
    fields { name ->
        when (name) {
            "effort", "type" -> if (currentToken() == JsonToken.VALUE_STRING) enabled = getString() !in setOf("none", "disabled")
            "thinkingBudget" -> if (currentToken() == JsonToken.VALUE_NUMBER_INT) enabled = getString() != "0"
        }
    }
    return enabled
}

// Extra paths inspected only for pricing must not change which endpoints the router admits.
private fun scanBlocks(input: JsonParser, required: MutableSet<String>?, level: String, api: ChatApi, externalInput: () -> Unit) {
    if (input.currentToken() == JsonToken.START_OBJECT) externalInput()
    if (input.currentToken() != JsonToken.START_ARRAY) return
    while (input.nextToken() != JsonToken.END_ARRAY) {
        scanBlock(input, required, level, api, externalInput)
        input.skipChildren()
    }
}

private val inlineBlockTypes = setOf("text", "input_text", "output_text", "message", "thinking", "redacted_thinking",
    "tool_use", "tool_result", "function_call", "function_call_output", "custom_tool_call", "custom_tool_call_output")

private fun scanFunctionResponse(input: JsonParser, externalInput: () -> Unit) {
    // response is caller-supplied JSON. Only the separate parts list can contain media.
    input.fields { name ->
        if (name == "parts") scanBlocks(input, null, "embedded", ChatApi.GEMINI, externalInput)
    }
}

private fun scanBlock(input: JsonParser, required: MutableSet<String>?, level: String, api: ChatApi, externalInput: () -> Unit) {
    var type: String? = null
    val nested = mutableSetOf<String>()
    input.fields { name ->
        if (input.currentToken() == JsonToken.VALUE_NULL) return@fields
        when (name) {
            "type" -> if (input.currentToken() == JsonToken.VALUE_STRING) type = input.getString()
            "role" -> if (level != "part" && input.currentToken() == JsonToken.VALUE_STRING) when (input.getString()) {
                "system", "developer" -> required?.add("systemInstruction")
                "tool", "function" -> required?.add("tools")
            }
            "parts", "content" -> if (level != "embedded")
                scanBlocks(input, nested, if (level == "part") "embedded" else "part", api, externalInput)
            "output" -> if (api == ChatApi.RESPONSES && level == "input")
                scanBlocks(input, null, "part", api, externalInput)
            "functionCall", "functionResponse" -> if (api == ChatApi.GEMINI && level == "part") {
                required?.add("tools")
                if (name == "functionResponse") scanFunctionResponse(input, externalInput)
            }
            "function_response" -> if (api == ChatApi.GEMINI && level == "part") scanFunctionResponse(input, externalInput)
            "tool_calls" -> if (api == ChatApi.CHAT_COMPLETIONS && level == "message" && input.nonEmptyArray())
                required?.add("tools")
            "image_url", "input_audio", "audio", "video", "file", "file_id", "source", "fileUri" -> externalInput()
            "inline_data", "file_data" -> if (api == ChatApi.GEMINI) externalInput()
            "inlineData", "fileData" -> if (api == ChatApi.GEMINI) {
                externalInput()
                if (level == "part" && required != null) input.fields { property ->
                    if (property == "mimeType" && input.currentToken() == JsonToken.VALUE_STRING &&
                        input.getString().startsWith("image/")) required.add("vision")
                }
            }
        }
    }
    if (type != null && type !in inlineBlockTypes) externalInput()
    if (required == null) return
    if (level != "part" || type == "tool_result") required.addAll(nested)
    when (type) {
        "image", "image_url", "input_image" -> required.add("vision")
        "tool_use", "tool_result", "function_call", "function_call_output" -> required.add("tools")
    }
}
