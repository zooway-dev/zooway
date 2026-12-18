package org.zooway.protocol.llm.transport

import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

internal fun JsonNode.text(name: String): String? = get(name)?.takeIf { it.isString }?.stringValue()

internal fun ObjectNode.exposeModel(publicModel: String?): Boolean {
    if (publicModel == null || !has("model") || text("model") == publicModel) return false
    put("model", publicModel)
    return true
}

class StatefulReference internal constructor(val param: String, val code: String, message: String) :
    ResponseStatusException(HttpStatus.BAD_REQUEST, message)

internal inline fun readObject(read: () -> ObjectNode?): ObjectNode? = try {
    read()
} catch (_: JacksonException) {
    null
}
