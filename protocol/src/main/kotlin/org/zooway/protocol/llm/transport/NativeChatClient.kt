package org.zooway.protocol.llm.transport

import org.zooway.common.catalog.ChatApi
import org.zooway.common.routing.ChannelRouting
import org.zooway.protocol.llm.conversion.ConvertedStream
import org.zooway.protocol.llm.sse.AnswerParts
import org.zooway.protocol.llm.sse.SseEventResult
import org.zooway.protocol.llm.usage.ChatUsageLog
import org.zooway.protocol.transport.InvalidUpstreamResponse
import org.springframework.http.HttpHeaders
import org.springframework.http.server.reactive.ServerHttpResponse
import reactor.core.publisher.Mono
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.ObjectReader
import tools.jackson.databind.node.ObjectNode

internal fun interface NativeChatExchange {
    fun execute(adapter: NativeChatClient, request: ObjectNode, downstream: ServerHttpResponse,
                execution: ChatExecution, wire: ChatWire): Mono<Void>
}

internal abstract class NativeChatClient(
    final override val protocol: String,
    final override val api: ChatApi,
    val upstreamPath: String,
    private val transport: NativeChatExchange,
) : ChatClient {
    open fun captureAnswer(parts: AnswerParts, kind: String?, body: ObjectNode) =
        parts.data("native", kind.orEmpty(), body)

    open val maxEventBytes = 256 * 1024

    final override fun execute(request: ObjectNode, downstream: ServerHttpResponse, execution: ChatExecution): Mono<Void> =
        execute(request, downstream, execution, StandardChatWire)

    fun execute(request: ObjectNode, downstream: ServerHttpResponse, execution: ChatExecution, wire: ChatWire): Mono<Void> =
        transport.execute(this, request, downstream, execution, wire)

    open fun setProtocolHeaders(outgoing: HttpHeaders, incoming: HttpHeaders) {}
    open fun expose(body: ObjectNode, publicModel: String?) = body.exposeModel(publicModel)

    open fun isErrorEnvelope(reply: ObjectNode) = reply.hasNonNull("error")

    protected open val sseEndMarker: String? = null
    protected open fun isUsageOnlyEvent(name: String?, body: ObjectNode) = false
    protected open fun errorContainer(type: String?, envelope: ObjectNode) = envelope

    private fun maskErrorEvent(type: String?, filtered: Boolean): ObjectNode {
        val masked = tools.jackson.databind.node.JsonNodeFactory.instance.objectNode()
        if (type != null) masked.put("type", type)
        val error = errorContainer(type, masked).putObject("error").put("message", "Provider request failed")
        if (filtered) error.put("code", "content_filter")
        return masked
    }

    open fun observeJson(reply: ObjectNode?, record: ChatUsageLog): String {
        reply?.observe(record)
        return "complete"
    }

    /** Each subscription owns its stream observer and its provisional usage. */
    protected abstract fun eventObserver(record: ChatUsageLog): (String?, ObjectNode?) -> String?

    protected abstract fun eventModelOwner(type: String?, body: ObjectNode, writingPublic: Boolean = false): ObjectNode?

    protected open fun outputDelta(type: String?, body: ObjectNode): String? = null
    protected open fun outputSnapshot(type: String?, body: ObjectNode): String? = null

    fun events(reader: ObjectReader, mapper: ObjectMapper, record: ChatUsageLog, publicModel: String?, maskErrors: Boolean = false,
               conversion: ConvertedStream? = null, hideUsageFrame: Boolean = false, sanitize: ((ObjectNode) -> Boolean)? = null,
               capture: ((String?, ObjectNode) -> Unit)? = null): (String?, String, Boolean, Long) -> SseEventResult {
        val observe = eventObserver(record)
        val endMarker = sseEndMarker
        var sawOutput = false
        return { name, data, writingPublic, receivedNanos ->
            if (endMarker != null && data.trim() == endMarker) {
                SseEventResult("done", frames = if (writingPublic) conversion?.accept(endMarker, null) else null)
            } else {
                val body = readObject { reader.readValue(data) }
                val type = body?.text("type")
                if (writingPublic && api != ChatApi.CHAT_COMPLETIONS && !name.isNullOrEmpty() &&
                    type != null && name != type) throw InvalidUpstreamResponse()
                if (writingPublic && body == null) throw InvalidUpstreamResponse()
                val kind = type ?: name
                val delta = body?.let { outputDelta(kind, it) }?.takeIf(String::isNotEmpty)
                val output = delta ?: if (sawOutput || body == null) null else outputSnapshot(kind, body)?.takeIf(String::isNotEmpty)
                if (!sawOutput && output != null) {
                    record.firstOutput(receivedNanos)
                    sawOutput = true
                }
                val owner = body?.let { eventModelOwner(kind, it, writingPublic) }
                val reason = observe(kind, body)
                // Keep reading through [DONE] so an intervening final usage event is still billed.
                val filtered = sanitize != null && body != null && filteredOutput(body)
                if (filtered) record.refusal(ChannelRouting.Cause.CONTENT, null)
                val reportedError = api == ChatApi.CHAT_COMPLETIONS && body != null &&
                    (publicModel != null && isErrorEnvelope(body) || sanitize != null && (kind == "error" || body.hasNonNull("error")))
                val changed = body != null && sanitize?.invoke(body) == true
                val mask = maskErrors && (reportedError || reason == "upstream_error" || sanitize != null && body?.hasNonNull("error") == true)
                if (body != null && !(sanitize != null && mask)) capture?.invoke(kind, body)
                // Observe the original provider model before editing the public representation.
                val frames = if (writingPublic) conversion?.accept(kind, body) else null
                val replacement = when {
                    conversion != null && sanitize == null -> null
                    mask && (writingPublic || sanitize != null) -> mapper.writeValueAsString(maskErrorEvent(kind, filtered))
                    writingPublic && body != null && owner != null && expose(owner, publicModel) || changed -> mapper.writeValueAsString(body)
                    else -> null
                }
                val hide = hideUsageFrame && body != null && isUsageOnlyEvent(name, body)
                SseEventResult(reason, replacement, reportedError, output.takeUnless { sanitize != null && mask }, frames, hide, unreadable = body == null)
            }
        }
    }

    protected fun ObjectNode.rawUsage(): ObjectNode? = (get("usage") as? ObjectNode)?.takeUnless { it.isEmpty }

    protected fun ObjectNode.modelContainer(field: String, writingPublic: Boolean): ObjectNode? =
        get(field) as? ObjectNode ?: if (writingPublic) throw InvalidUpstreamResponse() else null

    protected fun ObjectNode.observe(record: ChatUsageLog, finalUsage: Boolean = true) =
        record.observe(text("id"), rawUsage(), finalUsage, reportedModel = text("model"), serviceTier = reportedTier() ?: rawUsage()?.reportedTier())

    protected fun ObjectNode.reportedTier() = text("response_service_tier") ?: text("service_tier")
}
