package org.zooway.protocol.llm.conversion

import org.zooway.common.catalog.ChatApi
import org.zooway.protocol.transport.InvalidUpstreamResponse
import java.time.Instant
import tools.jackson.databind.node.ObjectNode

/** Formats public SSE envelopes. Only Responses needs a copy of streamed text for its final response snapshot. */
internal class PublicStream(private val api: ChatApi, private val model: String, private val id: String) {
    val created = Instant.now().epochSecond
    private val transcript = if (api == ChatApi.RESPONSES) StringBuilder() else null
    private var sequence = 0
    private var started = false
    private var hasText = false
    private val messageId = "msg_$id"

    fun text(delta: String, counts: () -> ObjectNode?): List<ByteArray> {
        val frames = mutableListOf<ByteArray>()
        if (!started) begin(frames, if (api == ChatApi.MESSAGES) counts() else null)
        when (api) {
            ChatApi.CHAT_COMPLETIONS -> frames += chatChunk(obj().put("content", delta))
            ChatApi.RESPONSES -> {
                val buffer = checkNotNull(transcript)
                if (delta.length > TRANSCRIPT_LIMIT - buffer.length) throw InvalidUpstreamResponse()
                buffer.append(delta)
                if (!hasText) {
                    frames += openItem(0, responseMessage("in_progress"))
                    frames += responseEvent("response.content_part.added", textPosition().set("part", responsePart("")))
                }
                frames += responseEvent("response.output_text.delta", textPosition().put("delta", delta))
            }
            ChatApi.MESSAGES -> {
                if (!hasText) frames += messageEvent("content_block_start", obj().put("index", 0)
                    .set("content_block", obj().put("type", "text").put("text", "")))
                frames += messageEvent("content_block_delta", obj().put("index", 0)
                    .set("delta", obj().put("type", "text_delta").put("text", delta)))
            }
            ChatApi.GEMINI -> frames += geminiChunk(listOf(Part.Text(delta)), null, null)
            else -> error("Unknown conversion protocol")
        }
        hasText = true
        return frames
    }

    fun finish(calls: List<Part.Call>, stop: Stop, counts: ObjectNode?): List<ByteArray> {
        val frames = mutableListOf<ByteArray>()
        if (!started) begin(frames, counts)
        val usage = publicUsage(api, counts)
        when (api) {
            ChatApi.CHAT_COMPLETIONS -> {
                for ((i, call) in calls.withIndex()) {
                    val tool = chatAssistant(listOf(call)).path("tool_calls")[0] as ObjectNode
                    frames += chatChunk(obj().set("tool_calls", arr().add(tool.put("index", i))))
                }
                frames += chatChunk(obj(), chatStop(stop))
                if (usage != null) frames += frame(chunkHeader().set("choices", arr()).set("usage", usage))
                frames += "data: [DONE]\n\n".toByteArray()
            }
            ChatApi.RESPONSES -> finishResponses(frames, calls, stop, counts)
            ChatApi.MESSAGES -> {
                if (hasText) frames += messageEvent("content_block_stop", obj().put("index", 0))
                for ((i, call) in calls.withIndex()) messageCall(frames, i + if (hasText) 1 else 0, call)
                val event = obj().set("delta", obj().put("stop_reason", messagesStop(stop)).putNull("stop_sequence"))
                if (usage != null) event.set("usage", usage)
                frames += messageEvent("message_delta", event)
                frames += messageEvent("message_stop", obj())
            }
            ChatApi.GEMINI -> frames += geminiChunk(calls, stop, usage)
            else -> error("Unknown conversion protocol")
        }
        return frames
    }

    private fun begin(frames: MutableList<ByteArray>, counts: ObjectNode?) {
        started = true
        when (api) {
            ChatApi.CHAT_COMPLETIONS -> frames += chatChunk(obj().put("role", "assistant"))
            ChatApi.RESPONSES -> {
                val response = Reply(id, model, created, emptyList(), Stop.END).json(api, null).put("status", "in_progress")
                frames += responseEvent("response.created", obj().set("response", response))
            }
            ChatApi.MESSAGES -> {
                val message = Reply(id, model, created, emptyList(), Stop.END).json(api, counts).putNull("stop_reason")
                // Some providers report input only at termination. A message_delta carries the final cumulative usage.
                if (!message.hasNonNull("usage")) message.set("usage", obj().put("input_tokens", 0).put("output_tokens", 0))
                frames += messageEvent("message_start", obj().set("message", message))
            }
            else -> Unit
        }
    }

    private fun finishResponses(frames: MutableList<ByteArray>, calls: List<Part.Call>, stop: Stop, counts: ObjectNode?) {
        val parts = mutableListOf<Part>()
        if (hasText) {
            val text = transcript.toString()
            parts += Part.Text(text)
            frames += responseEvent("response.output_text.done", textPosition().put("text", text))
            frames += responseEvent("response.content_part.done", textPosition().set("part", responsePart(text)))
        }
        parts += calls
        val response = Reply(id, model, created, parts, stop).json(api, counts)
        val items = response.path("output")
        if (hasText) frames += closeItem(0, items[0] as ObjectNode)
        for ((i, call) in calls.withIndex()) {
            val index = i + if (hasText) 1 else 0
            val item = items[index] as ObjectNode
            frames += openItem(index, item.deepCopy().put("status", "in_progress").put("arguments", ""))
            val position = obj().put("item_id", item.wireText("id")).put("output_index", index)
            frames += responseEvent("response.function_call_arguments.delta", position.deepCopy().put("delta", call.args.toString()))
            frames += responseEvent("response.function_call_arguments.done", position.put("arguments", call.args.toString()).put("name", call.name))
            frames += closeItem(index, item)
        }
        frames += responseEvent(if (stop == Stop.LIMIT) "response.incomplete" else "response.completed", obj().set("response", response))
    }

    private fun messageCall(frames: MutableList<ByteArray>, index: Int, call: Part.Call) {
        val start = obj().put("type", "tool_use").put("id", call.id).put("name", call.name).set("input", obj())
        frames += messageEvent("content_block_start", obj().put("index", index).set("content_block", start))
        val delta = obj().put("type", "input_json_delta").put("partial_json", call.args.toString())
        frames += messageEvent("content_block_delta", obj().put("index", index).set("delta", delta))
        frames += messageEvent("content_block_stop", obj().put("index", index))
    }

    private fun chatChunk(delta: ObjectNode, stop: String? = null): ByteArray {
        val chunk = chunkHeader()
        chunk.putArray("choices").addObject().put("index", 0).put("finish_reason", stop).set("delta", delta)
        return frame(chunk)
    }

    private fun chunkHeader() = obj().put("id", id).put("object", "chat.completion.chunk").put("created", created).put("model", model)
    private fun textPosition() = obj().put("output_index", 0).put("content_index", 0).put("item_id", messageId)
    private fun responsePart(text: String) = obj().put("type", "output_text").put("text", text).set("annotations", arr())
    private fun responseMessage(status: String) = obj().put("id", messageId).put("type", "message").put("status", status)
        .put("role", "assistant").set("content", arr())
    private fun openItem(index: Int, item: ObjectNode) = responseEvent("response.output_item.added", obj().put("output_index", index).set("item", item))
    private fun closeItem(index: Int, item: ObjectNode) = responseEvent("response.output_item.done", obj().put("output_index", index).set("item", item))
    private fun responseEvent(type: String, data: ObjectNode) = frame(data.put("type", type).put("sequence_number", sequence++), type)
    private fun messageEvent(type: String, data: ObjectNode) = frame(data.put("type", type), type)

    private fun geminiChunk(parts: List<Part>, stop: Stop?, usage: ObjectNode?): ByteArray {
        val body = obj().put("responseId", id).put("modelVersion", model)
        val candidate = body.putArray("candidates").addObject().put("index", 0)
        if (parts.isNotEmpty()) candidate.putObject("content").put("role", "model").set("parts", geminiParts(parts))
        if (stop != null) candidate.put("finishReason", if (stop == Stop.LIMIT) "MAX_TOKENS" else "STOP")
        if (usage != null) body.set("usageMetadata", usage)
        return frame(body)
    }

    private fun frame(data: ObjectNode, event: String? = null) =
        (if (event == null) "data: $data\n\n" else "event: $event\ndata: $data\n\n").toByteArray(Charsets.UTF_8)
}
