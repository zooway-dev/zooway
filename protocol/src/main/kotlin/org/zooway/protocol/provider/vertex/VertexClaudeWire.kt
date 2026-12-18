package org.zooway.protocol.provider.vertex

import org.zooway.protocol.llm.transport.ChatExecution
import org.zooway.protocol.llm.transport.ChatWire
import org.zooway.protocol.llm.transport.PreparedChatRequest
import org.springframework.http.HttpHeaders
import org.springframework.web.util.UriComponentsBuilder
import tools.jackson.databind.node.ObjectNode

internal object VertexClaudeWire : ChatWire {
    override fun prepare(body: ObjectNode, headers: HttpHeaders, execution: ChatExecution, defaultPath: String): PreparedChatRequest {
        val endpoint = execution.endpoint
        val streaming = body.path("stream").asBoolean(false)
        body.remove("model")
        body.put("anthropic_version", "vertex-2023-10-16")
        body.remove("anthropic_beta")
        headers.remove("anthropic-version")
        val betas = headers.remove("anthropic-beta").orEmpty().flatMap { it.split(',') }.map(String::trim).filter(String::isNotEmpty)
        if (betas.isNotEmpty()) body.putArray("anthropic_beta").also { values -> betas.distinct().forEach(values::add) }
        val method = if (streaming) "streamRawPredict" else "rawPredict"
        val uri = UriComponentsBuilder.fromUri(endpoint.baseUrl).pathSegment("models", endpoint.outboundModel + ":" + method).build().encode().toUri()
        return PreparedChatRequest(uri, streaming)
    }
}
