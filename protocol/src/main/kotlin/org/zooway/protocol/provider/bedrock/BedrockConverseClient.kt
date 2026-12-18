package org.zooway.protocol.provider.bedrock

import org.zooway.protocol.catalog.UpstreamEndpoint
import org.zooway.protocol.llm.conversion.Conversation
import org.zooway.protocol.llm.conversion.Part
import org.zooway.protocol.llm.conversion.ProviderConversationFormat
import org.zooway.protocol.llm.conversion.Reply
import org.zooway.protocol.llm.conversion.copyPresent
import org.zooway.protocol.llm.conversion.obj
import org.zooway.protocol.llm.conversion.reject
import org.zooway.protocol.llm.conversion.stopReason
import org.zooway.protocol.llm.conversion.wireText
import org.zooway.protocol.transport.InvalidUpstreamResponse
import java.net.URI
import org.springframework.http.MediaType
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode

internal const val BEDROCK_CONVERSE = "bedrock-converse"
internal val BEDROCK_EVENT_STREAM = MediaType.valueOf("application/vnd.amazon.eventstream")

internal fun converseUri(endpoint: UpstreamEndpoint, streaming: Boolean): URI {
    val root = endpoint.baseUrl.toASCIIString().trimEnd('/').removeSuffix("/openai/v1")
    val action = if (streaming) "converse-stream" else "converse"
    return URI.create("$root/model/${encodeBedrockSegment(endpoint.outboundModel)}/$action")
}

internal object BedrockConverseClient : ProviderConversationFormat {
    override fun request(conversation: Conversation): ObjectNode = conversation.bedrockRequest()
    override fun reply(body: ObjectNode, model: String, id: String, created: Long): Reply = bedrockReply(body, model, id, created)
}

private fun Conversation.bedrockRequest(): ObjectNode {
    val body = obj()
    val messages = body.putArray("messages")
    var lastRole = ""
    var content: ArrayNode? = null
    for (turn in turns) {
        if (turn.role == "system") {
            val system = body.withArray("system")
            for (part in turn.parts) system.addObject().put("text", (part as? Part.Text ?: reject("non-text system instruction")).text)
            continue
        }
        if (turn.role != lastRole) {
            content = messages.addObject().put("role", turn.role).putArray("content")
            lastRole = turn.role
        }
        for (part in turn.parts) writeContent(checkNotNull(content).addObject(), part)
    }
    val config = obj()
    config.copyPresent("maxTokens", maxOutput)
    config.copyPresent("temperature", temperature)
    config.copyPresent("topP", topP)
    if (!config.isEmpty) body.set("inferenceConfig", config)
    if (parallelCalls == false) reject("parallel_tool_calls=false on Converse")
    if (choice == "none") {
        if (turns.any { turn -> turn.parts.any { it is Part.Call || it is Part.Result } }) reject("tool_choice=none with Converse tool history")
        return body
    }
    if (tools.isEmpty()) {
        if (choice == "required" || namedChoice != null) reject("tool choice without tools")
        return body
    }
    val toolConfig = body.putObject("toolConfig")
    val specs = toolConfig.putArray("tools")
    for (fn in tools) {
        val spec = specs.addObject().putObject("toolSpec").put("name", fn.name)
        spec.copyPresent("description", fn.description)
        spec.putObject("inputSchema").set("json", fn.schema)
    }
    if (namedChoice != null) toolConfig.putObject("toolChoice").putObject("tool").put("name", namedChoice)
    else if (choice != null) toolConfig.putObject("toolChoice").putObject(if (choice == "required") "any" else "auto")
    return body
}

private fun writeContent(to: ObjectNode, part: Part) {
    when (part) {
        is Part.Text -> to.put("text", part.text)
        is Part.Call -> to.putObject("toolUse").put("toolUseId", part.id).put("name", part.name).set("input", part.args)
        is Part.Result -> to.putObject("toolResult").put("toolUseId", part.id).putArray("content").addObject().put("text", part.text)
    }
}

private fun bedrockReply(body: ObjectNode, model: String, id: String, created: Long): Reply {
    val message = body.path("output").path("message")
    val content = message.path("content")
    if (message.wireText("role") != "assistant" || !content.isArray) throw InvalidUpstreamResponse()
    val parts = content.values().map { block ->
        if (block.size() != 1) throw InvalidUpstreamResponse()
        if (block.has("text")) Part.Text(block.wireText("text"))
        else {
            val use = block.get("toolUse") ?: throw InvalidUpstreamResponse()
            Part.Call(use.wireText("toolUseId"), use.wireText("name"), use.get("input") as? ObjectNode ?: throw InvalidUpstreamResponse())
        }
    }
    return Reply(id, model, created, parts, stopReason(body.wireText("stopReason"), parts.any { it is Part.Call }))
}
