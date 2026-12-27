package org.zooway.protocol.llm.transport

import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.RuntimeCatalog
import org.zooway.protocol.catalog.UpstreamEndpoint
import org.zooway.protocol.llm.sse.AnswerParts
import org.zooway.protocol.llm.sse.SseResponseRelay
import org.zooway.protocol.llm.usage.ChatUsageLog
import java.net.URI
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.server.reactive.ServerHttpResponse
import org.springframework.web.reactive.function.client.ClientResponse
import org.springframework.web.util.UriComponentsBuilder
import reactor.core.publisher.Mono
import tools.jackson.databind.ObjectReader
import tools.jackson.databind.node.ObjectNode

/** One stateless client serves all endpoints that speak this protocol. */
interface ChatClient {
    val protocol: String
    val api: ChatApi get() = ChatApi.CHAT_COMPLETIONS

    fun requestModel(request: ObjectNode, publicModel: String?): String? = request.text("model")

    fun errorBody(status: HttpStatus, requestId: String?, message: String, stateful: StatefulReference?): Map<String, Any> {
        val type = when {
            status.is4xxClientError -> "invalid_request_error"
            status == HttpStatus.BAD_GATEWAY || status == HttpStatus.GATEWAY_TIMEOUT -> "upstream_error"
            else -> "server_error"
        }
        return mapOf("error" to mapOf("message" to message, "type" to type, "code" to status.value()))
    }

    fun supportsPrepaidHeaders(endpoint: UpstreamEndpoint) = true
    val supportsMeteredSearch: Boolean get() = false
    fun compatibility(endpoint: UpstreamEndpoint): RuntimeCatalog.Compat? = null
    fun includeUsage(request: ObjectNode, enabled: Boolean) = false
    fun adapt(request: ObjectNode, includeUsage: Boolean, compat: RuntimeCatalog.Compat?) {}
    fun hideUsageFrame(request: ObjectNode, endpoint: UpstreamEndpoint) = false

    /** Record vendor identifiers from the original response and render model metadata using execution.publicModel when supplied. */
    fun execute(request: ObjectNode, downstream: ServerHttpResponse, execution: ChatExecution): Mono<Void>
}

internal data class PreparedChatRequest(val uri: URI, val streaming: Boolean)

/** Bound when the endpoint snapshot is installed. Dynamic fields are prepared for each send. */
internal interface ChatWire {
    fun prepare(body: ObjectNode, headers: HttpHeaders, execution: ChatExecution, defaultPath: String): PreparedChatRequest
    val frames: ChatFrameDecoder? get() = null
    /** Remove private response metadata after metering, before either public delivery or body capture. */
    val sanitizeReply: ((ObjectNode) -> Boolean)? get() = null
}

internal object StandardChatWire : ChatWire {
    override fun prepare(body: ObjectNode, headers: HttpHeaders, execution: ChatExecution, defaultPath: String): PreparedChatRequest {
        val endpoint = execution.endpoint
        body.put("model", endpoint.outboundModel)
        val uri = UriComponentsBuilder.fromUri(endpoint.baseUrl).path(endpoint.requestPath ?: defaultPath).build(true).toUri()
        return PreparedChatRequest(uri, body.path("stream").asBoolean(false))
    }
}

/** Used for a supplier stream with framing other than SSE. */
internal interface ChatFrameDecoder {
    fun captureAnswer(parts: AnswerParts, kind: String?, body: ObjectNode)
    val contentType: MediaType
    fun forward(response: ClientResponse, downstream: ServerHttpResponse, execution: ChatExecution,
                record: ChatUsageLog, relay: SseResponseRelay, reader: ObjectReader): Mono<String>
}
