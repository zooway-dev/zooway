package org.zooway.protocol.provider.bailian

import org.zooway.common.billing.BillingMode
import org.zooway.common.billing.RealtimeFunding
import org.zooway.common.delegation.REALTIME_API
import org.zooway.common.delegation.RealtimeCall
import org.zooway.common.delegation.RealtimeFrameError
import org.zooway.common.delegation.RealtimeWebSocket
import org.zooway.common.observability.reporting.capture.ArchiveLog
import org.zooway.common.observability.RuntimeEvent
import org.zooway.common.observability.reporting.BillingStream
import org.zooway.common.observability.reporting.BillingStreamWriter
import org.zooway.protocol.catalog.UpstreamEndpoint
import org.zooway.protocol.events.ProtocolEvents
import org.zooway.protocol.realtime.RealtimeEvents
import org.zooway.protocol.realtime.RealtimeSessionAdapter
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.reactive.socket.CloseStatus
import org.springframework.web.reactive.socket.WebSocketMessage
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Mono
import tools.jackson.core.JacksonException
import tools.jackson.core.JsonToken
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

@Component
internal class BailianRealtimeAdapter : RealtimeSessionAdapter {
    override val api = REALTIME_API
    override val defaultVadSilenceMs = 800
    override fun supportsPrepaid(endpoint: UpstreamEndpoint) = RealtimeFunding.supportsModel(endpoint.outboundModel)
    override fun uri(endpoint: UpstreamEndpoint) = BailianRealtimeEvents.uri(endpoint)

    override fun headers(endpoint: UpstreamEndpoint): HttpHeaders {
        val token = endpoint.staticKey()
            ?: throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Realtime endpoint credentials unavailable")
        return HttpHeaders().apply {
            endpoint.upstreamHeaders.writeTo(this)
            setBearerAuth(token)
        }
    }

    override fun events(mapper: ObjectMapper, call: RealtimeCall, endpoint: UpstreamEndpoint, captureErrors: Boolean,
                        accounting: BillingMode, stream: BillingStream?) =
        BailianRealtimeEvents(mapper, call, endpoint, captureErrors, accounting, stream)
}

/** A DashScope response.done accounts for one turn. Audio buffers and transcripts never enter the ledger. */
internal class BailianRealtimeEvents(
    private val mapper: ObjectMapper, private val call: RealtimeCall, private val endpoint: UpstreamEndpoint,
    private val captureErrors: Boolean = false,
    private val accounting: BillingMode = BillingMode.current,
    private val stream: BillingStream? = null,
) : RealtimeEvents {
    companion object {
        private val terminalStatuses = setOf("completed", "cancelled", "failed", "incomplete")

        fun uri(endpoint: UpstreamEndpoint) = RealtimeWebSocket.uri(endpoint.baseUrl, "/api-ws/v1/realtime", "model", endpoint.outboundModel)
    }

    private val reader = mapper.readerFor(ObjectNode::class.java).with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
        .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
    private val active = ConcurrentHashMap<String, Instant>()
    private val recorded = ConcurrentHashMap<String,Instant>()
    private val lastReceipt = ConcurrentHashMap<String, Pair<String, JsonNode>>()
    private val rounds = ConcurrentHashMap<String,Int>()

    override fun fundedRound(id: String, round: Int) { rounds.putIfAbsent(id,round) }
    private val ended = AtomicReference<String?>()
    @Volatile private var sessionId: String? = null
    private val errorFrame = java.util.concurrent.atomic.AtomicLong()

    override fun invalidFrame(frame: WebSocketMessage, client: Boolean) {
        if (!captureErrors || !org.zooway.common.observability.reporting.capture.InferenceLog.enabled) return
        val mime = if (frame.type == WebSocketMessage.Type.TEXT) "application/json" else "application/octet-stream"
        val kind = if (client) "realtime_error_input" else "realtime_error_output"
        ArchiveLog("protocol", call.attempt, call.teamId ?: return, call.userId ?: return, call.keyId ?: return,
            REALTIME_API, kind, mime, frame = errorFrame.getAndIncrement()).buffer(frame.payload, final = true)
    }

    override fun fromClient(frame: WebSocketMessage): String? = inspect(frame, client = true)
    override fun fromVendor(frame: WebSocketMessage): String? = inspect(frame, client = false)

    /** At most one metering frame per socket waits for disk. Netty can release its inbound buffer immediately. */
    override fun localVendorFrame(frame: WebSocketMessage, textMessage: (String) -> WebSocketMessage): Mono<WebSocketMessage> {
        if (frame.type != WebSocketMessage.Type.TEXT && frame.type != WebSocketMessage.Type.BINARY) return Mono.just(frame.retain())
        var receipt: CompletableFuture<Void>? = null
        val rewritten = inspect(frame, client = false) { type, fields -> receipt = observe(type, fields, stream) }
        val pending = receipt ?: return Mono.just(if (rewritten == null) frame.retain() else textMessage(rewritten))
        val text = rewritten ?: frame.payloadAsText
        // Once accepted, disconnecting the caller must not cancel the supplier's receipt.
        return Mono.fromFuture(pending, true).then(Mono.fromSupplier { textMessage(text) })
    }

    private fun inspect(frame: WebSocketMessage, client: Boolean, onVendor: ((String, ObjectNode) -> Unit)? = null): String? {
        val invalid = if (client) CloseStatus.BAD_DATA else CloseStatus.SERVER_ERROR
        val payload = frame.payload
        val position = payload.readPosition()
        var errorFrame = false
        try {
            if (frame.type != WebSocketMessage.Type.TEXT) throw RealtimeFrameError(CloseStatus.NOT_ACCEPTABLE)
            val type = typeOf(payload, invalid)
            errorFrame = !client && type == "error"
            if (!client && endpoint.hideProviderInErrors && type == "error")
                return """{"type":"error","error":{"message":"Provider request failed"}}"""
            val container = when {
                client && type == "session.update" -> "session"
                client && type == "response.create" -> "response"
                !client && (type == "session.created" || type == "session.updated") -> "session"
                !client && (type == "response.created" || type == "response.done") -> "response"
                else -> return null
            }
            payload.readPosition(position)
            val event: ObjectNode = payload.asInputStream().use { reader.readTree(it) as? ObjectNode ?: throw RealtimeFrameError(invalid) }
            val fields = event.get(container) as? ObjectNode ?: return null
            if (!client && type == "response.done")
                errorFrame = fields.path("status").asString() == "failed" || fields.path("status_details").hasNonNull("error")
            if (client) checkVoice(fields) else if (onVendor != null) onVendor(type, fields) else observe(type, fields, null)
            val masked = !client && endpoint.hideProviderInErrors && type == "response.done" &&
                fields.path("status_details").hasNonNull("error")
            if (masked) (fields.get("status_details") as ObjectNode).putObject("error").put("message", "Provider request failed")
            val model = fields.get("model") ?: return if (masked) mapper.writeValueAsString(event) else null
            if (client && (!model.isString || model.stringValue() != call.publicModel)) throw RealtimeFrameError(CloseStatus.POLICY_VIOLATION)
            val target = if (client) endpoint.outboundModel else call.publicModel
            if (model.isString && model.stringValue() == target && !masked) return null
            fields.put("model", target)
            return mapper.writeValueAsString(event)
        } catch (_: JacksonException) {
            errorFrame = true
            throw RealtimeFrameError(invalid)
        } catch (failure: RealtimeFrameError) {
            errorFrame = true
            throw failure
        } finally {
            payload.readPosition(position)
            if (errorFrame) invalidFrame(frame, client)
        }
    }

    private fun checkVoice(fields: ObjectNode) {
        if (call.teamId == null) return
        val value = fields.get("voice") ?: return
        val voice = value.takeIf { it.isString }?.stringValue().orEmpty()
        // DashScope binds a clone to its target model and names it {target_model}-{prefix}-{unique_id}.
        // Published system voices include TTS-prefixed multilingual IDs that are also valid on Realtime.
        if (voice.isEmpty() || voice.any { it !in 'A'..'Z' && it !in 'a'..'z' && it !in '0'..'9' && it !in "-_." } ||
            voice.startsWith(endpoint.model + "-", ignoreCase = true)) {
            throw RealtimeFrameError(CloseStatus.POLICY_VIOLATION)
        }
    }

    // The vast majority of messages carry base64 audio. Skip their values without allocating a tree or copying the text.
    private fun typeOf(payload: DataBuffer, invalid: CloseStatus): String = payload.asInputStream().use { input ->
        mapper.createParser(input).use { parser ->
            if (parser.nextToken() != JsonToken.START_OBJECT) throw RealtimeFrameError(invalid)
            var type: String? = null
            while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
                val name = parser.currentName()
                val token = parser.nextToken()
                if (name == "type") {
                    if (type != null || token != JsonToken.VALUE_STRING) throw RealtimeFrameError(invalid)
                    type = parser.getString()
                } else parser.skipChildren()
            }
            if (parser.currentToken() != JsonToken.END_OBJECT || parser.nextToken() != null) throw RealtimeFrameError(invalid)
            type ?: throw RealtimeFrameError(invalid)
        }
    }

    private fun observe(type: String, fields: ObjectNode, spool: BillingStream?): CompletableFuture<Void>? {
        val id = fields.get("id")?.takeIf { it.isString }?.stringValue()
            ?.takeIf { it.isNotBlank() && it.length <= 256 && it.none(Char::isISOControl) } ?: return null
        when (type) {
            "session.created", "session.updated" -> sessionId = id
            "response.created" -> {
                val at = Instant.now()
                if (spool == null) created(id, at, null) else return spool.submit { emit -> created(id, at, emit) }
            }
            "response.done" -> {
                val rawStatus = fields.get("status")?.takeIf { it.isString }?.stringValue()
                val status = rawStatus?.takeIf { it in terminalStatuses } ?: "unknown"
                val usage = bailianRealtimeUsage(fields.get("usage"), status, endpoint)
                val at = Instant.now()
                if (spool == null) record(id, status, usage, "response.done", at, null)
                else return spool.submit { emit -> record(id, status, usage, "response.done", at, emit) }
            }
        }
        return null
    }

    private fun created(id: String, at: Instant, emit: BillingStreamWriter?) {
        if (recorded.containsKey(id)) return
        active.putIfAbsent(id, at)
        // A deadline can close the session from another event loop while response.created is being read.
        ended.get()?.let { record(id, "unknown", null, it, at, emit) }
    }

    override fun end(reason: String) {
        val at = Instant.now()
        if (stream == null) finish(reason, at, null)
        else stream.finish { emit -> finish(reason, at, emit) }
    }

    private fun finish(reason: String, at: Instant, emit: BillingStreamWriter?) {
        if (ended.compareAndSet(null, reason)) active.keys.forEach { record(it, "unknown", null, reason, at, emit) }
    }

    private fun record(id: String, status: String, usage: JsonNode?, reason: String, at: Instant, emit: BillingStreamWriter?) {
        val observed = active[id]
        val previous = recorded.putIfAbsent(id, observed ?: Instant.MIN)
        if (usage == null && previous != null) return
        if (usage != null) {
            val receipt = status to usage
            if (lastReceipt.put(id, receipt) == receipt) return
        }
        val turnStarted = observed ?: previous?.takeUnless { it==Instant.MIN }
        active.remove(id)
        val event = RuntimeEvent("protocol", "realtime_response_usage", at, call.attempt.requestId(), call.attempt.attemptId())
        event["api"] = REALTIME_API
        event["providerId"] = endpoint.providerId
        event["endpointId"] = endpoint.id
        event["publicModel"] = call.publicModel
        event["model"] = endpoint.model
        event["outboundModel"] = endpoint.outboundModel
        event["sessionId"] = sessionId
        event["upstreamResponseId"] = id
        rounds[id]?.let { event["fundedRound"] = it }
        // A session can span several price versions. A missing response.created leaves this turn's start unknown.
        event["startedAt"] = turnStarted?.toString()
        event["reason"] = reason
        event["status"] = status
        event["usageFinal"] = usage != null
        event["usage"] = usage
        call.teamId?.let { event["teamId"] = it.toString() }
        call.userId?.let { event["userId"] = it.toString() }
        call.keyId?.let { event["keyId"] = it.toString() }
        if (emit == null) ProtocolEvents.billing(event, accounting) else emit(event, ProtocolEvents.writer)
        ProtocolEvents.trace(event)
    }

}
