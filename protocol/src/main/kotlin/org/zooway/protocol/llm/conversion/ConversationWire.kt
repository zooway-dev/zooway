package org.zooway.protocol.llm.conversion

import org.zooway.common.catalog.ChatApi
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode

internal fun Conversation.toWire(api: ChatApi, model: String, stream: Boolean): ObjectNode {
    val body = obj()
    if (api != ChatApi.GEMINI) body.put("model", model).put("stream", stream)
    val system = turns.filter { it.role == "system" }.flatMap { it.parts }.joinToString("\n") { (it as Part.Text).text }
    val history = turns.filter { it.role != "system" }
    val config = if (api == ChatApi.GEMINI) body.putObject("generationConfig") else body
    config.copyPresent("temperature", temperature)
    config.copyPresent(if (api == ChatApi.GEMINI) "topP" else "top_p", topP)
    when (api) {
        ChatApi.CHAT_COMPLETIONS -> {
            body.copyPresent("max_tokens", maxOutput)
            val messages = body.putArray("messages")
            if (system.isNotEmpty()) messages.addObject().put("role", "system").put("content", system)
            history.forEach { messages.chatTurn(it) }
        }
        ChatApi.RESPONSES -> {
            body.put("store", false)
            body.copyPresent("max_output_tokens", maxOutput)
            if (system.isNotEmpty()) body.put("instructions", system)
            val input = body.putArray("input")
            for (turn in history) for (part in turn.parts) input.responseItem(turn.role, part)
        }
        ChatApi.MESSAGES -> {
            body.set("max_tokens", checkNotNull(maxOutput))
            if (system.isNotEmpty()) body.put("system", system)
            val messages = body.putArray("messages")
            for (turn in history) messages.addObject().put("role", turn.role).set("content", anthropicContent(turn.parts))
        }
        ChatApi.GEMINI -> {
            config.copyPresent("maxOutputTokens", maxOutput)
            if (system.isNotEmpty()) body.putObject("systemInstruction").putArray("parts").addObject().put("text", system)
            val contents = body.putArray("contents")
            for (turn in history) contents.addObject().put("role", if (turn.role == "assistant") "model" else "user")
                .set("parts", geminiParts(turn.parts))
        }
        else -> error("Unknown conversion protocol")
    }
    if (tools.isNotEmpty()) writeTools(api, body, tools)
    if (choice != null || namedChoice != null) writeChoice(api, body)
    parallelCalls?.let { allowed ->
        when (api) {
            ChatApi.GEMINI -> if (!allowed) reject("parallel_tool_calls=false on Gemini")
            ChatApi.MESSAGES -> {
                val choice = body.withObjectProperty("tool_choice")
                if (!choice.has("type")) choice.put("type", "auto")
                if (choice.path("type").asString() != "none") choice.put("disable_parallel_tool_use", !allowed)
            }
            else -> body.put("parallel_tool_calls", allowed)
        }
    }
    return body
}

private fun ArrayNode.chatTurn(turn: Turn) {
    if (turn.role == "assistant") {
        add(chatAssistant(turn.parts))
        return
    }
    for (part in turn.parts) when (part) {
        is Part.Text -> addObject().put("role", "user").put("content", part.text)
        is Part.Result -> addObject().put("role", "tool").put("tool_call_id", part.id).put("content", part.text)
        is Part.Call -> reject("function call in user content")
    }
}

internal fun chatAssistant(parts: List<Part>): ObjectNode {
    val message = obj().put("role", "assistant")
    val text = parts.filterIsInstance<Part.Text>().joinToString("") { it.text }
    if (parts.any { it is Part.Text }) message.put("content", text) else message.putNull("content")
    val calls = parts.filterIsInstance<Part.Call>()
    if (calls.isNotEmpty()) {
        val tools = message.putArray("tool_calls")
        for (call in calls) tools.addObject().put("type", "function").put("id", call.id)
            .putObject("function").put("name", call.name).put("arguments", call.args.toString())
    }
    return message
}

private fun ArrayNode.responseItem(role: String, part: Part) {
    when (part) {
        is Part.Text -> addObject().put("role", role).put("content", part.text)
        is Part.Call -> add(responseCall(part))
        is Part.Result -> addObject().put("type", "function_call_output").put("call_id", part.id).put("output", part.text)
    }
}

internal fun responseCall(call: Part.Call): ObjectNode = obj().put("type", "function_call").put("call_id", call.id)
    .put("name", call.name).put("arguments", call.args.toString())

internal fun anthropicContent(parts: List<Part>): ArrayNode = arr().also { content ->
    for (part in parts) when (part) {
        is Part.Text -> content.addObject().put("type", "text").put("text", part.text)
        is Part.Call -> content.addObject().put("type", "tool_use").put("id", part.id).put("name", part.name).set("input", part.args)
        is Part.Result -> content.addObject().put("type", "tool_result").put("tool_use_id", part.id).put("content", part.text)
    }
}

internal fun geminiParts(parts: List<Part>): ArrayNode = arr().also { content ->
    for (part in parts) when (part) {
        is Part.Text -> content.addObject().put("text", part.text)
        is Part.Call -> content.addObject().putObject("functionCall").put("id", part.id).put("name", part.name).set("args", part.args)
        is Part.Result -> content.addObject().putObject("functionResponse").put("id", part.id).put("name", part.name)
            .putObject("response").put("output", part.text)
    }
}

private fun writeTools(api: ChatApi, body: ObjectNode, tools: List<FunctionTool>) {
    val array = body.putArray("tools")
    val decls = if (api == ChatApi.GEMINI) array.addObject().putArray("functionDeclarations") else array
    for (tool in tools) {
        val decl = when (api) {
            ChatApi.CHAT_COMPLETIONS -> decls.addObject().put("type", "function").putObject("function")
            ChatApi.RESPONSES -> decls.addObject().put("type", "function").put("strict", false)
            else -> decls.addObject()
        }
        decl.put("name", tool.name)
        decl.copyPresent("description", tool.description)
        val field = when (api) {
            ChatApi.MESSAGES -> "input_schema"
            ChatApi.GEMINI -> "parametersJsonSchema"
            else -> "parameters"
        }
        decl.set(field, tool.schema)
    }
}

private fun Conversation.writeChoice(api: ChatApi, body: ObjectNode) {
    val name = namedChoice
    when (api) {
        ChatApi.CHAT_COMPLETIONS -> if (name == null) body.put("tool_choice", choice)
            else body.putObject("tool_choice").put("type", "function").putObject("function").put("name", name)
        ChatApi.RESPONSES -> if (name == null) body.put("tool_choice", choice)
            else body.putObject("tool_choice").put("type", "function").put("name", name)
        ChatApi.MESSAGES -> {
            val item = body.putObject("tool_choice")
            if (name != null) item.put("type", "tool").put("name", name)
            else item.put("type", if (choice == "required") "any" else choice)
        }
        ChatApi.GEMINI -> {
            val config = body.putObject("toolConfig").putObject("functionCallingConfig")
            if (name != null) config.put("mode", "ANY").putArray("allowedFunctionNames").add(name)
            else config.put("mode", if (choice == "required") "ANY" else choice?.uppercase())
        }
        else -> error("Unknown conversion protocol")
    }
}
