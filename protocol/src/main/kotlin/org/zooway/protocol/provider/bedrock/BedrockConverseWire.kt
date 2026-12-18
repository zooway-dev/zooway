package org.zooway.protocol.provider.bedrock

import org.zooway.protocol.llm.conversion.ConvertedStream
import org.zooway.protocol.llm.conversion.textOrNull
import org.zooway.protocol.llm.conversion.wireText
import org.zooway.protocol.llm.sse.AnswerParts
import org.zooway.protocol.llm.sse.SseInferenceLog
import org.zooway.protocol.llm.sse.SseResponseRelay
import org.zooway.protocol.llm.transport.ChatExecution
import org.zooway.protocol.llm.transport.ChatFrameDecoder
import org.zooway.protocol.llm.transport.ChatWire
import org.zooway.protocol.llm.transport.PreparedChatRequest
import org.zooway.protocol.llm.transport.text
import org.zooway.protocol.llm.usage.ChatUsageLog
import org.zooway.protocol.transport.InvalidUpstreamResponse
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.server.reactive.ServerHttpResponse
import org.springframework.web.reactive.function.client.ClientResponse
import reactor.core.publisher.Mono
import tools.jackson.core.JacksonException
import tools.jackson.databind.ObjectReader
import tools.jackson.databind.node.ObjectNode

internal object BedrockConverseWire : ChatWire, ChatFrameDecoder {
    override val frames get() = this
    override val contentType = BEDROCK_EVENT_STREAM
    override fun captureAnswer(parts: AnswerParts, kind: String?, body: ObjectNode) = parts.bedrock(kind, body)

    override fun prepare(body: ObjectNode, headers: HttpHeaders, execution: ChatExecution, defaultPath: String) =
        PreparedChatRequest(converseUri(execution.endpoint, execution.sourceStreaming), execution.sourceStreaming)

    override fun forward(response: ClientResponse, downstream: ServerHttpResponse, execution: ChatExecution,
                         record: ChatUsageLog, relay: SseResponseRelay, reader: ObjectReader): Mono<String> {
        val converted = ConvertedStream(checkNotNull(execution.conversion), execution.publicModel ?: execution.endpoint.outboundModel,
            execution.attempt.attemptId(), record::observedTokens)
        val stream = BedrockConverseStream(reader, converted, record, relay.archive, relay::isAttached, relay.answer?.let { it::accept })
        return relay.forwardFrames(response, downstream, stream::accept, stream::end, { "complete" }) {
            downstream.statusCode = response.statusCode()
            downstream.headers.contentType = MediaType.TEXT_EVENT_STREAM
        }
    }
}

private fun AnswerParts.bedrock(event: String?, body: ObjectNode) {
    val path = "content/" + body.path("contentBlockIndex").asInt(0)
    when (event) {
        "contentBlockStart" -> {
            val tool = body.path("start").path("toolUse")
            text("tool_id", path, tool.text("toolUseId"))
            text("tool_name", path, tool.text("name"))
            extras(tool, path, "toolUseId", "name")
            extras(body.path("start"), path, "toolUse")
        }
        "contentBlockDelta" -> {
            val delta = body.path("delta")
            text("text", path, delta.text("text"))
            text("tool_arguments", path, delta.path("toolUse").text("input"))
            extras(delta, path, "text", "toolUse")
        }
        "messageStop" -> { reason("message", body.text("stopReason")); extras(body, "message", "stopReason") }
        "metadata" -> extras(body, event, "usage")
        "messageStart", "contentBlockStop" -> extras(body, event, "role", "contentBlockIndex")
        else -> data("native", event.orEmpty(), body)
    }
}

private class BedrockConverseStream(private val reader: ObjectReader, private val projection: ConvertedStream,
                                      private val record: ChatUsageLog, private val archiveLog: SseInferenceLog, private val attached: () -> Boolean,
                                      private val capture: ((String?, ObjectNode) -> Unit)? = null) {
    private val frames = BedrockEventStream()
    private var index = 1L
    private var piece = 0L
    private var started = false
    private var stopped = false
    private var sawUsage = false

    fun accept(chunk: ByteArray, emit: (ByteArray) -> Unit) {
        val received = System.nanoTime()
        var output: String? = null
        fun archive(from: Int, end: Int, complete: Boolean) {
            piece = archiveLog.write(index, piece, chunk, from, end, complete, output)
            if (complete) {
                index++
                piece = 0
                output = null
            }
        }
        frames.accept(chunk, ::archive, ::invalidFrame) { type, bytes, from, end ->
            val body = try { reader.readValue<ObjectNode>(bytes, from, end - from) } catch (_: JacksonException) { null }
            if (body == null) throw InvalidUpstreamResponse()
            capture?.invoke(type, body)
            val delta = body.path("delta")
            output = when (type) {
                "contentBlockStart" -> body.path("start").path("toolUse").textOrNull("name")
                "contentBlockDelta" -> delta.textOrNull("text") ?: delta.path("toolUse").textOrNull("input")
                else -> null
            }
            if (!output.isNullOrEmpty()) record.firstOutput(received)
            consume(type, body, emit)
        }
    }

    private fun consume(type: String, body: ObjectNode, emit: (ByteArray) -> Unit) {
        if (!started && type != "messageStart" || stopped && type != "metadata") throw InvalidUpstreamResponse()
        // A detached caller no longer needs public JSON or accumulated tool arguments. Still consume metadata and exceptions.
        if (!attached() && type in setOf("contentBlockStart", "contentBlockDelta", "contentBlockStop")) return
        val index = body.path("contentBlockIndex").asInt(-1)
        when (type) {
            "messageStart" -> {
                if (started || body.wireText("role") != "assistant") throw InvalidUpstreamResponse()
                started = true
            }
            "contentBlockStart" -> {
                val use = body.path("start").path("toolUse")
                projection.startTool(index, use.wireText("toolUseId"), use.wireText("name"))
            }
            "contentBlockDelta" -> {
                val delta = body.path("delta")
                if (index < 0 || delta.size() != 1) throw InvalidUpstreamResponse()
                if (delta.has("text")) projection.textDelta(delta.wireText("text")).forEach(emit)
                else projection.toolArguments(index, delta.path("toolUse").wireText("input"))
            }
            "contentBlockStop" -> if (index < 0) throw InvalidUpstreamResponse()
            "messageStop" -> {
                projection.stop(body.wireText("stopReason"))
                stopped = true
            }
            "metadata" -> {
                if (!stopped || sawUsage) throw InvalidUpstreamResponse()
                sawUsage = true
                record.observe(null, body.get("usage") as? ObjectNode)
            }
            else -> throw InvalidUpstreamResponse()
        }
    }

    fun end(emit: (ByteArray) -> Unit) {
        frames.end(::invalidFrame)
        if (!stopped) throw InvalidUpstreamResponse()
        if (attached()) projection.eof().forEach(emit)
    }

    private fun invalidFrame(bytes: ByteArray, end: Int) = archiveLog.issue(index, "invalid_event", bytes, end)
}
