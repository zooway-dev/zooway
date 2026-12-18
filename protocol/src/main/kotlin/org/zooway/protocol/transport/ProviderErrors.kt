package org.zooway.protocol.transport

import org.zooway.common.delegation.ProviderTaskError
import org.springframework.http.MediaType
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

internal fun providerErrorObject(mapper: ObjectMapper, bytes: ByteArray): ObjectNode? {
    if (bytes.isEmpty()) return null
    return try { mapper.readTree(bytes) as? ObjectNode } catch (_: JacksonException) { null }
}

internal fun providerTaskError(status: Int, type: MediaType?, body: ByteArray, json: ObjectNode?, credential: String?): ProviderTaskError {
    val error = json?.get("error")
    val field = error?.get("message").text() ?: json?.get("message").text()
        ?: json?.path("output")?.get("message").text() ?: error.text()
    val text = if (json != null) field else plainMessage(type, body)
    return ProviderTaskError(status, ProviderTaskError.boundedMessage(text, credential))
}

private fun plainMessage(type: MediaType?, body: ByteArray): String? {
    if (type != null && !MediaType.TEXT_PLAIN.isCompatibleWith(type)) return null
    val text = String(body, 0, minOf(body.size, 4 * ProviderTaskError.MAX_MESSAGE), type?.charset ?: Charsets.UTF_8)
    return when (text.firstOrNull { !it.isWhitespace() }) {
        '{', '[', '<' -> null
        else -> text
    }
}

private fun JsonNode?.text() = this?.takeIf { it.isString }?.stringValue()
