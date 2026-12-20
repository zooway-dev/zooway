package org.zooway.protocol.diagnostics

import org.zooway.common.i18n.UiLanguage
import org.zooway.common.catalog.ChatApi
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

internal val nativeProbeCases = mapOf(
    ChatApi.GEMINI to listOf("base_liveness", "systemInstruction", "tools.functionDeclarations", "generationConfig.responseSchema",
        "generationConfig.thinkingConfig", "inlineData.image"),
    ChatApi.RESPONSES to listOf("base_liveness", "instructions", "tools.function", "text.format", "reasoning.effort", "input_image"),
    ChatApi.MESSAGES to listOf("base_liveness", "system", "tools.input_schema", "output_config.format", "thinking", "image.source"),
)

internal fun probeCapability(field: String) = when (field) {
    // A forced choice constrains the mode. Its result must not overwrite the ordinary tools verdict.
    "tools", "tools / tool_choice", "tools.functionDeclarations", "tools.function", "tools.input_schema" -> "tools"
    "image_url", "inlineData.image", "input_image", "image.source" -> "vision"
    "response_format.json_schema", "generationConfig.responseSchema", "text.format", "output_config.format" -> "structuredOutput"
    "reasoning_effort", "generationConfig.thinkingConfig", "reasoning.effort", "thinking" -> "thinking"
    "instructions", "system", "systemInstruction" -> "systemInstruction"
    else -> null
}

// A uniform 32 x 32 red RGB PNG. It contains no external URL or user data.
private const val image = "iVBORw0KGgoAAAANSUhEUgAAACAAAAAgCAIAAAD8GO2jAAAAKElEQVR4nO3NsQ0AAAzCMP5/un0CNkuZ41wybXsHAAAAAAAAAAAAxR4yw/wuPL6QkAAAAABJRU5ErkJggg=="
private const val systemAnswer = "atlas-violet"
private const val schemaAnswer = "neptune-ink"
private const val system = "Reply with exactly $systemAnswer"

internal fun applyNativeProbe(body: ObjectNode, api: ChatApi, features: Set<String>, prompt: String) {
    val supported = nativeProbeCases[api] ?: listOf("image_url", "response_format.json_schema")
    for (field in features.intersect(supported)) when (field) {
        "instructions", "system" -> body.put(field, system)
        "systemInstruction" -> body.putObject(field).putArray("parts").addObject().put("text", system)
        "reasoning.effort" -> body.putObject("reasoning").put("effort", "low")
        "thinking" -> body.putObject("thinking").put("type", "adaptive")
        "generationConfig.thinkingConfig" -> body.withObjectProperty("generationConfig").putObject("thinkingConfig").put("includeThoughts", true)
        "tools.functionDeclarations", "tools.function", "tools.input_schema" -> functionProbe(body, api)
        "response_format.json_schema", "generationConfig.responseSchema", "text.format", "output_config.format" -> schemaProbe(body, api)
        "image_url", "inlineData.image", "input_image", "image.source" -> imageProbe(body, api, prompt)
    }
}

private fun functionProbe(body: ObjectNode, api: ChatApi) {
    val item = body.putArray("tools").addObject()
    val function = when (api) {
        ChatApi.GEMINI -> {
            body.putObject("toolConfig").putObject("functionCallingConfig").put("mode", "ANY")
            item.putArray("functionDeclarations").addObject()
        }
        ChatApi.MESSAGES -> {
            body.putObject("tool_choice").put("type", "tool").put("name", "ping")
            item
        }
        else -> {
            body.putObject("tool_choice").put("type", "function").put("name", "ping")
            item.put("type", "function")
        }
    }
    function.put("name", "ping").put("description", "A connectivity test")
        .putObject(if (api == ChatApi.MESSAGES) "input_schema" else "parameters").put("type", "object").putObject("properties")
}

private fun schemaProbe(body: ObjectNode, api: ChatApi) {
    val schema = when (api) {
        ChatApi.CHAT_COMPLETIONS -> body.putObject("response_format").put("type", "json_schema").putObject("json_schema")
            .put("name", "probe").put("strict", true).putObject("schema")
        ChatApi.GEMINI -> body.withObjectProperty("generationConfig").put("responseMimeType", "application/json").putObject("responseSchema")
        ChatApi.MESSAGES -> body.putObject("output_config").putObject("format").put("type", "json_schema").putObject("schema")
        else -> body.putObject("text").putObject("format").put("name", "probe").put("type", "json_schema").put("strict", true).putObject("schema")
    }
    schema.put("type", "object").putArray("required").add("marker")
    if (api != ChatApi.GEMINI) schema.put("additionalProperties", false)
    schema.putObject("properties").putObject("marker").put("type", "string").putArray("enum").add(schemaAnswer)
}

private fun imageProbe(body: ObjectNode, api: ChatApi, prompt: String) {
    if (api == ChatApi.GEMINI) {
        (body.path("contents").first() as ObjectNode).withArrayProperty("parts").addObject().putObject("inlineData")
            .put("mimeType", "image/png").put("data", image)
        return
    }
    val message = if (api == ChatApi.RESPONSES) body.putArray("input").addObject().put("role", "user")
        else body.path("messages").first() as ObjectNode
    val parts = message.putArray("content")
    parts.addObject().put("type", if (api == ChatApi.RESPONSES) "input_text" else "text").put("text", prompt)
    val part = parts.addObject()
    when (api) {
        ChatApi.MESSAGES -> part.put("type", "image").putObject("source").put("type", "base64").put("media_type", "image/png").put("data", image)
        ChatApi.RESPONSES -> part.put("type", "input_image").put("image_url", "data:image/png;base64,$image")
        else -> part.put("type", "image_url").putObject("image_url").put("url", "data:image/png;base64,$image")
    }
}

internal fun nativeProbeObserved(api: ChatApi, field: String, reply: JsonNode?, mapper: ObjectMapper): Boolean {
    if (reply == null) return false
    val parts = when (api) {
        ChatApi.GEMINI -> reply.path("candidates").firstOrNull()?.path("content")?.path("parts")?.toList().orEmpty()
        ChatApi.MESSAGES -> reply.path("content").toList()
        ChatApi.RESPONSES -> reply.path("output").flatMap { listOf(it) + it.path("content").toList() }
        else -> emptyList()
    }
    val text = if (api == ChatApi.CHAT_COMPLETIONS) reply.path("choices").firstOrNull()?.path("message")?.path("content")?.asString("").orEmpty()
        else parts.joinToString("") { it.path("text").asString("") }
    return when (probeCapability(field)) {
        "tools" -> parts.any { it.path("functionCall").path("name").asString("") == "ping" ||
                (it.path("type").asString("") in setOf("function_call", "tool_use") && it.path("name").asString("") == "ping") }
        "vision" -> text.trim().trimEnd('.').equals("red", ignoreCase = true)
        "systemInstruction" -> text.trim() == systemAnswer
        "structuredOutput" -> try { mapper.readTree(text)?.path("marker")?.asString("") == schemaAnswer } catch (_: tools.jackson.core.JacksonException) { false }
        "thinking" -> parts.any { it.path("type").asString("") in setOf("thinking", "reasoning") || it.path("thought").asBoolean(false) } ||
            reply.path("usageMetadata").path("thoughtsTokenCount").asLong(0) > 0 ||
            reply.path("usage").path("output_tokens_details").path("reasoning_tokens").asLong(0) > 0
        else -> false
    }
}

/** Only an explicit unsupported input identifies a capability. Invalid pictures, quota or an unrelated 400 are inconclusive. */
internal fun fieldRejected(field: String, reply: JsonNode?): Boolean {
    val error = reply?.path("error") ?: return false
    if (error.path("code").asString("").lowercase() !in setOf("unsupported_parameter", "unsupported_field", "unsupported_feature", "unsupported_modality")) return false
    val param = error.path("param").asString("").lowercase()
    val names = when (probeCapability(field)) {
        "tools" -> setOf("tools", "tools.functiondeclarations")
        "vision" -> setOf("image", "vision", "input_image", "image_url", "inlinedata")
        else -> setOf(field.lowercase())
    }
    return param in names
}

internal fun diagnosticBody(mapper: ObjectMapper, api: ChatApi, prompt: String, limit: Int, features: Set<String>,
                            language: UiLanguage = UiLanguage.ZH_CN): ObjectNode {
    val body = mapper.createObjectNode()
    when (api) {
        ChatApi.CHAT_COMPLETIONS -> {
            val messages = body.putArray("messages")
            if ("role: developer" in features) messages.addObject().put("role", "developer").put("content", "Respond concisely.")
            messages.addObject().put("role", "user").put("content", prompt)
            body.put(if ("max_completion_tokens" in features) "max_completion_tokens" else "max_tokens", limit)
            if ("reasoning_effort" in features) body.put("reasoning_effort", "low")
            if ("stream_options.include_usage" in features) body.putObject("stream_options").put("include_usage", true)
            if ("tools" in features || "tools / tool_choice" in features || "tool_choice.function" in features) {
                val function = body.putArray("tools").addObject().put("type","function").putObject("function").put("name","ping")
                function.putObject("parameters").put("type","object").putObject("properties")
                if ("tools / tool_choice" in features || "tool_choice.function" in features)
                    body.putObject("tool_choice").put("type","function").putObject("function").put("name","ping")
                if ("tool_choice.function" in features) body.putObject("thinking").put("type", "disabled")
            }
        }
        ChatApi.RESPONSES -> body.put("input", prompt).put("max_output_tokens", limit)
        ChatApi.MESSAGES -> {
            body.put("max_tokens", limit).putArray("messages").addObject().put("role", "user").put("content", prompt)
        }
        ChatApi.GEMINI -> {
            body.putArray("contents").addObject().putArray("parts").addObject().put("text", prompt)
            body.putObject("generationConfig").put("maxOutputTokens", limit)
        }
        ChatApi.SYSTEM_ONE -> throw ResponseStatusException(HttpStatus.BAD_REQUEST, language.text("probe.unsupported"))
    }
    applyNativeProbe(body, api, features, prompt)
    return body
}
