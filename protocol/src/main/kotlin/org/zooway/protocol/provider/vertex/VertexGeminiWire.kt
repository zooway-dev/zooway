package org.zooway.protocol.provider.vertex

import org.zooway.protocol.llm.dialect.GeminiWire
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.node.ObjectNode

internal object VertexGeminiWire : GeminiWire() {
    override fun countRequest(body: ObjectNode, nested: ObjectNode, model: String) {
        if (body.size() != 1) throw ResponseStatusException(HttpStatus.BAD_REQUEST, "countTokens accepts one source of content")
        nested.remove("model")
        body.removeAll()
        body.setAll(nested)
    }
}
