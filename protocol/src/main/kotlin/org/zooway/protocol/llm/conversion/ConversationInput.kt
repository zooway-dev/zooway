package org.zooway.protocol.llm.conversion

import org.zooway.common.catalog.ChatApi
import tools.jackson.core.JacksonException
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.exc.JsonNodeException
import tools.jackson.databind.node.ObjectNode

/** Reads a complete turn history. Function results are associated with a call from that same history. */
internal class ConversationInput(private val api: ChatApi, private val mapper: ObjectMapper) {
    private val conversation = Conversation()
    private val pending = linkedMapOf<String, String>()
    private val ids = mutableSetOf<String>()
    private var nextCall = 1

    fun read(body: ObjectNode): Conversation {
        when (api) {
            ChatApi.CHAT_COMPLETIONS -> chat(body)
            ChatApi.RESPONSES -> responses(body)
            ChatApi.MESSAGES -> messages(body)
            ChatApi.GEMINI -> gemini(body)
            else -> reject(api.profile)
        }
        if (conversation.turns.none { it.role != "system" }) reject("empty conversation")
        return conversation
    }

    private fun limits(body: JsonNode, max: String, topP: String = "top_p") {
        conversation.maxOutput = body.get(max)?.takeUnless { it.isNull }
        conversation.topP = body.get(topP)
        conversation.temperature = body.get("temperature")
    }

    private fun chat(body: ObjectNode) {
        body.fields("model", "messages", "stream", "max_tokens", "max_completion_tokens", "temperature", "top_p",
            "tools", "tool_choice", "stream_options", "n", "store", "parallel_tool_calls")
        if (body.hasNonNull("n") && body.path("n").asInt() != 1) reject("n")
        if (body.path("store").asBoolean(false)) reject("store")
        body.get("stream_options")?.takeUnless { it.isNull }?.fields("include_usage")
        if (body.hasNonNull("max_completion_tokens") && body.hasNonNull("max_tokens")) reject("conflicting output limits")
        limits(body, if (body.hasNonNull("max_completion_tokens")) "max_completion_tokens" else "max_tokens")
        parallel(body)
        for (item in body.array("messages")) chatMessage(item)
        for (tool in body.optionalArray("tools")) {
            tool.fields("type", "function")
            if (tool.string("type") != "function") reject("hosted tools")
            function(tool.path("function"), "parameters")
        }
        choice(body.get("tool_choice"))
    }

    private fun chatMessage(item: JsonNode) {
        val role = item.string("role")
        if (role == "tool") {
            item.fields("role", "content", "tool_call_id")
            turn("user", listOf(result(item.string("tool_call_id"), null, plain(item.path("content")))))
            return
        }
        item.fields("role", "content", "tool_calls")
        val parts = textParts(item.get("content")).toMutableList<Part>()
        for (tool in item.optionalArray("tool_calls")) {
            if (role != "assistant" || tool.string("type") != "function") reject("tool_calls")
            tool.fields("id", "type", "function")
            val fn = tool.path("function")
            fn.fields("name", "arguments")
            parts += call(tool.string("id"), fn.string("name"), arguments(fn.string("arguments")))
        }
        turn(role, parts)
    }

    private fun responses(body: ObjectNode) {
        body.fields("model", "input", "instructions", "stream", "max_output_tokens", "temperature", "top_p",
            "tools", "tool_choice", "store", "parallel_tool_calls")
        if (body.path("store").asBoolean(false)) reject("store")
        limits(body, "max_output_tokens")
        parallel(body)
        body.get("instructions")?.takeUnless { it.isNull }?.let { turn("system", textParts(it)) }
        val input = body.path("input")
        if (input.isString) turn("user", textParts(input)) else for (item in body.array("input")) responseItem(item)
        for (tool in body.optionalArray("tools")) {
            if (tool.string("type") != "function") reject("hosted tools")
            function(tool, "parameters", "type")
        }
        choice(body.get("tool_choice"))
    }

    private fun responseItem(item: JsonNode) {
        when (item.path("type").asString("message")) {
            "message" -> {
                item.fields("type", "role", "content", "id", "status")
                turn(item.string("role"), textParts(item.get("content")))
            }
            "function_call" -> {
                item.fields("type", "name", "arguments", "call_id", "id", "status")
                turn("assistant", listOf(call(item.string("call_id"), item.string("name"), arguments(item.string("arguments")))))
            }
            "function_call_output" -> {
                item.fields("type", "call_id", "output", "id", "status")
                turn("user", listOf(result(item.string("call_id"), null, plain(item.path("output")))))
            }
            else -> reject(item.path("type").asString(""))
        }
    }

    private fun messages(body: ObjectNode) {
        body.fields("model", "messages", "system", "max_tokens", "stream", "temperature", "top_p", "tools", "tool_choice")
        limits(body, "max_tokens")
        body.get("system")?.let { turn("system", textParts(it)) }
        for (item in body.array("messages")) {
            item.fields("role", "content")
            val role = item.string("role")
            val content = item.path("content")
            if (role !in setOf("assistant", "user")) reject("messages.role")
            val parts = if (content.isString) textParts(content) else item.array("content").values().map { anthropicPart(role, it) }
            turn(role, parts)
        }
        for (tool in body.optionalArray("tools")) {
            if (tool.hasNonNull("type") && tool.string("type") != "custom") reject("hosted tools")
            function(tool, "input_schema", "type", "cache_control")
        }
        choice(body.get("tool_choice"))
    }

    private fun anthropicPart(role: String, part: JsonNode): Part = when (part.string("type")) {
        "text" -> text(part)
        "tool_use" -> {
            part.fields("id", "type", "name", "input", "cache_control")
            if (role != "assistant") reject("tool_use role")
            call(part.string("id"), part.string("name"), part.path("input") as? ObjectNode ?: reject("tool_use.input"))
        }
        "tool_result" -> {
            part.fields("type", "tool_use_id", "content", "is_error", "cache_control")
            if (role != "user" || part.path("is_error").asBoolean(false)) reject("tool_result role or is_error")
            result(part.string("tool_use_id"), null, plain(part.path("content")))
        }
        else -> reject(part.string("type"))
    }

    private fun gemini(body: ObjectNode) {
        body.fields("contents", "systemInstruction", "generationConfig", "tools", "toolConfig")
        val config = body.path("generationConfig")
        if (!config.isMissingNode) {
            config.fields("temperature", "topP", "maxOutputTokens", "candidateCount", "responseModalities")
            if (config.has("candidateCount") && config.path("candidateCount").asInt() != 1) reject("candidateCount")
            val modalities = config.get("responseModalities")
            if (modalities != null && (!modalities.isArray || modalities.size() != 1 || modalities[0].asString("") != "TEXT"))
                reject("responseModalities")
            limits(config, "maxOutputTokens", "topP")
        }
        body.get("systemInstruction")?.let { item ->
            item.fields("parts", "role")
            turn("system", item.array("parts").values().map {
                it.fields("text")
                Part.Text(it.string("text"))
            })
        }
        for (item in body.array("contents")) {
            item.fields("role", "parts")
            val role = item.path("role").asString("user")
            if (role != "model" && role != "user") reject("contents.role")
            turn(if (role == "model") "assistant" else "user", item.array("parts").values().map { geminiPart(role, it) })
        }
        for (tool in body.optionalArray("tools")) {
            tool.fields("functionDeclarations")
            for (declaration in tool.array("functionDeclarations")) {
                if (declaration.has("parameters") && declaration.has("parametersJsonSchema")) reject("two parameter schemas")
                val key = if (declaration.has("parametersJsonSchema")) "parametersJsonSchema" else "parameters"
                function(declaration, key)
            }
        }
        val toolConfig = body.get("toolConfig") ?: return
        toolConfig.fields("functionCallingConfig")
        val calling = toolConfig.path("functionCallingConfig")
        calling.fields("mode", "allowedFunctionNames")
        if (calling.has("allowedFunctionNames")) {
            val names = calling.array("allowedFunctionNames")
            if (calling.string("mode") != "ANY" || names.size() != 1) reject("allowedFunctionNames")
            conversation.namedChoice = names[0].takeIf { it.isString }?.stringValue() ?: reject("allowedFunctionNames")
        } else conversation.choice = when (calling.string("mode")) {
            "AUTO" -> "auto"; "ANY" -> "required"; "NONE" -> "none"; else -> reject("functionCallingConfig.mode")
        }
    }

    private fun geminiPart(role: String, part: JsonNode): Part {
        if (part.size() != 1) reject("multi-field or signed Gemini part")
        if (part.has("text")) return Part.Text(part.string("text"))
        if (role == "model" && part.has("functionCall")) {
            val fn = part.path("functionCall")
            fn.fields("id", "name", "args")
            val args = fn.get("args") ?: obj()
            return call(geminiId(fn), fn.string("name"), args as? ObjectNode ?: reject("functionCall.args"))
        }
        if (role != "user" || !part.has("functionResponse")) reject("non-text Gemini part")
        val fn = part.path("functionResponse")
        fn.fields("id", "name", "response")
        val data = fn.path("response") as? ObjectNode ?: reject("functionResponse.response")
        val text = if (data.size() == 1 && data.path("output").isString) data.string("output") else data.toString()
        return result(geminiId(fn), fn.string("name"), text)
    }

    private fun geminiId(fn: JsonNode): String? {
        val id = fn.get("id") ?: return null
        if (id.isNull) return null
        if (!id.isString) throw JsonNodeException.from(id, "Expected a string Gemini function id")
        return id.stringValue()
    }

    private fun turn(role: String, parts: List<Part>) {
        if (role !in setOf("user", "assistant", "system", "developer") || parts.isEmpty()) reject("role or empty content")
        val normalized = if (role == "developer") "system" else role
        if (normalized == "system" && conversation.turns.any { it.role != "system" }) reject("mid-history system instruction")
        conversation.turns += Turn(normalized, parts)
    }

    private fun call(id: String?, name: String, args: ObjectNode): Part.Call {
        val key = id ?: "call_${nextCall++}"
        if (name.isBlank() || key.isBlank() || !ids.add(key)) reject("duplicate or empty function identity")
        pending[key] = name
        return Part.Call(key, name, args)
    }

    private fun result(id: String?, name: String?, value: String): Part.Result {
        val key = id ?: pending.entries.singleOrNull { it.value == name }?.key ?: reject("ambiguous function result")
        val declared = pending.remove(key) ?: reject("function result without its call")
        if (name != null && declared != name) reject("function result name")
        return Part.Result(key, declared, value)
    }

    private fun function(tool: JsonNode, schemaField: String, vararg extra: String) {
        tool.fields("name", "description", schemaField, "strict", *extra)
        if (tool.path("strict").asBoolean(false)) reject("strict tool schema")
        val schema = (tool.get(schemaField) ?: obj().put("type", "object")) as? ObjectNode ?: reject(schemaField)
        val normalized = if (schemaField == "parameters" && api == ChatApi.GEMINI) geminiSchema(schema) else schema
        conversation.tools += FunctionTool(tool.string("name"), tool.get("description"), normalized)
    }

    private fun parallel(body: JsonNode) {
        val field = body.get("parallel_tool_calls") ?: return
        if (!field.isNull) {
            if (!field.isBoolean) reject("parallel_tool_calls")
            conversation.parallelCalls = field.booleanValue()
        }
    }

    private fun geminiSchema(schema: ObjectNode): ObjectNode {
        schema.fields("type", "description", "properties", "items", "required", "enum")
        val normalized = schema.deepCopy()
        if (schema.has("type")) normalized.put("type", schema.string("type").lowercase())
        if (schema.has("items")) normalized.set("items", geminiSchema(schema.path("items") as? ObjectNode ?: reject("items")))
        if (schema.has("properties")) {
            val props = normalized.putObject("properties")
            for ((name, value) in schema.path("properties").properties())
                props.set(name, geminiSchema(value as? ObjectNode ?: reject("properties")))
        }
        return normalized
    }

    private fun choice(item: JsonNode?) {
        if (item == null || item.isNull) return
        if (item.isString) {
            val value = item.stringValue()
            if (value !in setOf("auto", "required", "none")) reject("tool_choice")
            conversation.choice = value
            return
        }
        val parallel = item.get("disable_parallel_tool_use")
        if (parallel != null) {
            if (api != ChatApi.MESSAGES || !parallel.isBoolean) reject("disable_parallel_tool_use")
            conversation.parallelCalls = !parallel.booleanValue()
        }
        when (val type = item.string("type")) {
            "auto", "any", "none" -> {
                item.fields("type", "disable_parallel_tool_use")
                conversation.choice = if (type == "any") "required" else type
            }
            "tool", "function" -> {
                item.fields("type", "name", "function", "disable_parallel_tool_use")
                val fn = item.get("function")
                fn?.fields("name")
                conversation.namedChoice = (fn ?: item).string("name")
            }
            else -> reject("tool_choice.type")
        }
    }

    private fun arguments(json: String): ObjectNode = try {
        mapper.readerFor(ObjectNode::class.java).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue<ObjectNode>(json)
            ?: reject("function arguments")
    } catch (_: JacksonException) { reject("function arguments") }

    private fun plain(data: JsonNode) = textParts(data).joinToString("") { it.text }
    private fun textParts(node: JsonNode?): List<Part.Text> = when {
        node == null || node.isNull -> emptyList()
        node.isString -> listOf(Part.Text(node.stringValue()))
        node.isArray -> node.values().map(::text)
        else -> reject("text content")
    }

    private fun text(node: JsonNode): Part.Text {
        node.fields("type", "text", "cache_control", "annotations")
        if (node.has("annotations") && !node.path("annotations").isEmpty) reject("annotations")
        if (node.string("type") !in setOf("text", "input_text", "output_text")) reject("non-text content")
        return Part.Text(node.string("text"))
    }
}
