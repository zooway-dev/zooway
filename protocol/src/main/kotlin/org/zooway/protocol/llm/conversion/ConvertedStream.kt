package org.zooway.protocol.llm.conversion

import org.zooway.common.catalog.ChatApi
import org.zooway.protocol.transport.InvalidUpstreamResponse
import tools.jackson.databind.node.ObjectNode

/** Fed sequentially by the original provider subscription. Text is forwarded as each delta arrives. */
internal class ConvertedStream(
    private val conversion: ConversationConversion, private val model: String, private val id: String,
    private val counts: () -> ObjectNode?,
) {
    private val writer = PublicStream(conversion.inbound, model, id)
    private val pending = linkedMapOf<Int, PendingCall>()
    private var pendingChars = 0L
    private var finish: String? = null
    private var done = false
    // Responses supplies a final complete snapshot. It can carry a suffix missing from earlier deltas.
    private val responsePrefix = if (conversion.native == ChatApi.RESPONSES) StringBuilder() else null

    private class PendingCall(var id: String? = null, var name: String? = null, val arguments: StringBuilder = StringBuilder(),
                              var input: ObjectNode? = null)

    fun accept(kind: String?, body: ObjectNode?): List<ByteArray> {
        if (done) return emptyList()
        if (body == null) {
            if (conversion.native == ChatApi.CHAT_COMPLETIONS && kind == "[DONE]") return complete()
            throw InvalidUpstreamResponse()
        }
        if (body.hasNonNull("error") || kind == "error" || kind == "response.failed") throw InvalidUpstreamResponse()
        val frames = mutableListOf<ByteArray>()
        when (conversion.native) {
            ChatApi.CHAT_COMPLETIONS -> chat(body, frames)
            ChatApi.MESSAGES -> messages(kind, body, frames)
            ChatApi.GEMINI -> gemini(body, frames)
            ChatApi.RESPONSES -> responses(kind, body, frames)
            else -> error("Unknown conversion protocol")
        }
        return frames
    }

    fun eof(): List<ByteArray> {
        if (done) return emptyList()
        // Gemini can send a cumulative usage-only frame after finishReason and signals completion by HTTP EOF.
        if (conversion.native != ChatApi.GEMINI && !conversion.usesProviderFormat) throw InvalidUpstreamResponse()
        return complete()
    }

    fun textDelta(value: String): List<ByteArray> = writer.text(value, counts)
    fun startTool(index: Int, id: String, name: String) {
        if (index in pending) throw InvalidUpstreamResponse()
        setCall(index, Part.Call(id, name, obj()))
    }
    fun toolArguments(index: Int, value: String) = append(pending[index] ?: throw InvalidUpstreamResponse(), value)
    fun stop(reason: String) { finish = reason }

    private fun text(delta: String, frames: MutableList<ByteArray>) {
        if (delta.isEmpty()) return
        responsePrefix?.let {
            if (delta.length > TRANSCRIPT_LIMIT - it.length) throw InvalidUpstreamResponse()
            it.append(delta)
        }
        frames += writer.text(delta, counts)
    }

    private fun chat(body: ObjectNode, frames: MutableList<ByteArray>) {
        val choices = body.path("choices")
        if (!choices.isArray || choices.size() > 1) throw InvalidUpstreamResponse()
        val choice = choices.firstOrNull() ?: return
        if (choice.path("index").asInt(0) != 0) throw InvalidUpstreamResponse()
        val delta = choice.path("delta")
        if (!delta.isObject || delta.hasNonNull("content") && !delta.path("content").isString) throw InvalidUpstreamResponse()
        if (delta.hasNonNull("refusal") || delta.hasNonNull("audio")) throw InvalidUpstreamResponse()
        delta.textOrNull("content")?.let { text(it, frames) }
        for (tool in delta.path("tool_calls")) {
            val index = tool.path("index").asInt(-1)
            val call = pendingCall(index)
            tool.textOrNull("id")?.let {
                if (it.length > 1024 || call.id != null && call.id != it) throw InvalidUpstreamResponse()
                account(it.length)
                call.id = it
            }
            val fn = tool.path("function")
            fn.textOrNull("name")?.let { name ->
                if ((call.name?.length ?: 0) + name.length > 1024) throw InvalidUpstreamResponse()
                account(name.length)
                call.name = (call.name ?: "") + name
            }
            append(call, fn.textOrNull("arguments"))
        }
        choice.textOrNull("finish_reason")?.let { finish = it }
    }

    private fun messages(kind: String?, body: ObjectNode, frames: MutableList<ByteArray>) {
        val index = body.path("index").asInt(-1)
        when (kind) {
            "message_start", "ping", "content_block_stop" -> Unit
            "content_block_start" -> when (val part = readMessagePart(body.path("content_block"))) {
                is Part.Text -> text(part.text, frames)
                is Part.Call -> setCall(index, part)
                else -> throw InvalidUpstreamResponse()
            }
            "content_block_delta" -> {
                val delta = body.path("delta")
                when (delta.textOrNull("type")) {
                    "text_delta" -> text(delta.wireText("text"), frames)
                    "input_json_delta" -> append(pending[index] ?: throw InvalidUpstreamResponse(), delta.wireText("partial_json"))
                    else -> throw InvalidUpstreamResponse()
                }
            }
            "message_delta" -> body.path("delta").textOrNull("stop_reason")?.let { finish = it }
            "message_stop" -> frames += complete()
            else -> throw InvalidUpstreamResponse()
        }
    }

    private fun responses(kind: String?, body: ObjectNode, frames: MutableList<ByteArray>) {
        when (kind) {
            "response.created", "response.in_progress", "response.content_part.added", "response.content_part.done",
            "response.output_text.done", "response.function_call_arguments.done", "response.output_item.done" -> Unit
            "response.output_text.delta" -> text(body.wireText("delta"), frames)
            "response.output_item.added" -> {
                val item = body.path("item")
                if (item.textOrNull("type") == "function_call") {
                    val call = pendingCall(body.path("output_index").asInt(-1))
                    call.id = item.wireText("call_id")
                    call.name = item.wireText("name")
                    append(call, item.textOrNull("arguments"))
                }
            }
            "response.function_call_arguments.delta" ->
                append(pending[body.path("output_index").asInt(-1)] ?: throw InvalidUpstreamResponse(), body.wireText("delta"))
            "response.completed", "response.incomplete" -> finishResponse(body, frames)
            else -> if (kind == null || !kind.startsWith("response.reasoning")) throw InvalidUpstreamResponse()
        }
    }

    private fun finishResponse(body: ObjectNode, frames: MutableList<ByteArray>) {
        val snapshot = body.get("response") as? ObjectNode ?: throw InvalidUpstreamResponse()
        val reply = conversion.reply(snapshot, model, id, writer.created)
        val fullText = reply.parts.filterIsInstance<Part.Text>().joinToString("") { it.text }
        val prefix = checkNotNull(responsePrefix)
        if (!fullText.startsWith(prefix)) throw InvalidUpstreamResponse()
        if (fullText.length > prefix.length) text(fullText.substring(prefix.length), frames)
        // The terminal snapshot contains complete function arguments and IDs, including snapshot-only providers.
        pending.clear()
        for ((i, call) in reply.parts.filterIsInstance<Part.Call>().withIndex()) setCall(i, call)
        finish = chatStop(reply.stop)
        frames += complete()
    }

    private fun gemini(body: ObjectNode, frames: MutableList<ByteArray>) {
        val candidates = body.path("candidates")
        if (candidates.size() > 1 || body.path("promptFeedback").hasNonNull("blockReason")) throw InvalidUpstreamResponse()
        val candidate = candidates.firstOrNull() ?: return
        if (candidate.path("index").asInt(0) != 0) throw InvalidUpstreamResponse()
        for (part in candidate.path("content").path("parts")) when (val value = readGeminiPart(part, "call_${pending.size + 1}")) {
            is Part.Text -> text(value.text, frames)
            is Part.Call -> setCall(pending.size, value)
            else -> Unit
        }
        candidate.textOrNull("finishReason")?.let { finish = it }
    }

    private fun complete(): List<ByteArray> {
        val calls = pending.values.map { call ->
            val args = if (call.arguments.isNotEmpty()) parseArgs(conversion.mapper, call.arguments.toString()) else call.input ?: obj()
            Part.Call(call.id ?: throw InvalidUpstreamResponse(), call.name ?: throw InvalidUpstreamResponse(), args)
        }
        if (calls.distinctBy { it.id }.size != calls.size) throw InvalidUpstreamResponse()
        val stop = stopReason(finish, calls.isNotEmpty())
        done = true
        return writer.finish(calls, stop, counts())
    }

    private fun setCall(index: Int, call: Part.Call) {
        account(call.args.toString().length + call.id.length + call.name.length)
        val current = pendingCall(index)
        current.id = call.id
        current.name = call.name
        current.input = call.args
    }

    private fun append(call: PendingCall, delta: String?) {
        if (delta == null) return
        account(delta.length)
        call.arguments.append(delta)
    }

    private fun pendingCall(index: Int): PendingCall {
        if (index < 0 || (index !in pending && pending.size >= 1024)) throw InvalidUpstreamResponse()
        return pending.getOrPut(index, ::PendingCall)
    }

    private fun account(length: Int) {
        pendingChars += length
        if (pendingChars > TRANSCRIPT_LIMIT) throw InvalidUpstreamResponse()
    }
}
