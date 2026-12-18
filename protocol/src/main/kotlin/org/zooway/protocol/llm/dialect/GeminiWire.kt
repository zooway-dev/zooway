package org.zooway.protocol.llm.dialect

import org.zooway.common.catalog.GeminiAction
import org.zooway.protocol.catalog.UpstreamEndpoint
import org.zooway.protocol.llm.transport.ChatExecution
import org.zooway.protocol.llm.transport.ChatWire
import org.zooway.protocol.llm.transport.PreparedChatRequest
import org.zooway.protocol.llm.transport.rejectedBeforeProvider
import org.zooway.protocol.llm.transport.text
import java.net.URI
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.util.UriComponentsBuilder
import tools.jackson.databind.node.ObjectNode

private fun geminiUri(endpoint: UpstreamEndpoint, action: GeminiAction): URI {
    val builder = UriComponentsBuilder.fromUri(endpoint.baseUrl)
    val basePath = endpoint.baseUrl.path.trimEnd('/')
    if (!basePath.endsWith("/v1beta") && !basePath.endsWith("/publishers/google")) builder.pathSegment("v1beta")
    builder.pathSegment("models", endpoint.outboundModel.removePrefix("models/") + ":" + action.wire)
    if (action == GeminiAction.STREAM) builder.queryParam("alt", "sse")
    return builder.build().encode().toUri()
}

internal open class GeminiWire : ChatWire {
    override fun prepare(body: ObjectNode, headers: HttpHeaders, execution: ChatExecution, defaultPath: String): PreparedChatRequest {
        val action = GeminiAction.entries.firstOrNull { it.wire == execution.requestHeaders.getFirst(GeminiAction.HEADER) }
            ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Missing Gemini action")
        try {
            prepareBody(body, action, execution)
        } catch (failure: ResponseStatusException) {
            throw rejectedBeforeProvider(execution.requestHeaders, failure)
        }
        return PreparedChatRequest(geminiUri(execution.endpoint, action), action == GeminiAction.STREAM)
    }

    private fun prepareBody(body: ObjectNode, action: GeminiAction, execution: ChatExecution) {
        if (body.has("model") || body.has("stream")) throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Gemini selects model and action in the URL")
        val nested = body.get("generateContentRequest") ?: body.get("generate_content_request") ?: return
        if (action != GeminiAction.COUNT || nested !is ObjectNode)
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "generateContentRequest is a countTokens input")
        val model = nested.text("model")?.removePrefix("models/")
        if (model != null && model != execution.publicModel)
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Mismatched model in generateContentRequest")
        countRequest(body, nested, execution.endpoint.outboundModel)
    }

    protected open fun countRequest(body: ObjectNode, nested: ObjectNode, model: String) {
        nested.put("model", "models/" + model.removePrefix("models/"))
    }

    companion object : GeminiWire()
}
