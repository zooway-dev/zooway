package org.zooway.protocol.transport

import org.zooway.common.delegation.HttpReply
import org.zooway.common.delegation.HttpResponseReader
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.http.MediaType
import org.springframework.web.reactive.function.client.ClientResponse
import reactor.core.publisher.Mono
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

internal open class ProviderResponseReader<T : HttpReply>(mapper: ObjectMapper, maxBytes: Int,
    create: (HttpStatusCode, MediaType?, ObjectNode?, ByteArray?, String?) -> T) : HttpResponseReader<T>(mapper, maxBytes, create) {
    internal fun providerJson(response: ClientResponse, credential: String?, largeError: Boolean = false,
                              taskResult: (ObjectNode) -> Boolean = { false }): Mono<T> = body(response).map { bytes ->
        if (!response.statusCode().is2xxSuccessful) {
            val error = if (largeError || bytes.size <= 65536) providerErrorObject(mapper, bytes) else null
            return@map errorReply(response, bytes, error, response.statusCode(), credential)
        }
        val json = parse(bytes, HttpStatus.BAD_GATEWAY)
        val error = json.hasNonNull("error") && !taskResult(json) ||
            json.hasNonNull("code") && !json.hasNonNull("output") && !json.hasNonNull("data")
        if (error) errorReply(response, bytes, json, HttpStatus.BAD_GATEWAY, credential) else response.reply(json, null)
    }

    internal fun speechReply(response: ClientResponse, credential: String?): Mono<T> = body(response).map { bytes ->
        if (response.statusCode().is2xxSuccessful) audioReply(response, bytes)
        else errorReply(response, bytes, providerErrorObject(mapper, bytes), response.statusCode(), credential)
    }

    private fun errorReply(response: ClientResponse, bytes: ByteArray, json: ObjectNode?, publicStatus: HttpStatusCode, credential: String?) =
        response.reply(null, bytes, publicStatus).also { reply ->
            reply.providerRequestId = json?.get("request_id")?.takeIf { it.isString }?.stringValue()
            reply.providerError = providerTaskError(response.statusCode().value(), reply.type, bytes, json, credential)
        }

}
