package org.zooway.protocol.transport

import org.springframework.core.io.buffer.DataBufferLimitException
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.server.reactive.ServerHttpResponse
import org.springframework.web.reactive.function.client.ClientResponse
import org.springframework.web.server.ResponseStatusException

internal fun ClientResponse.copyStatusAndTypeTo(response: ServerHttpResponse, defaultContentType: String) {
    response.statusCode = statusCode()
    val contentType = headers().asHttpHeaders().getFirst(HttpHeaders.CONTENT_TYPE) ?: defaultContentType
    response.headers.set(HttpHeaders.CONTENT_TYPE, contentType)
    if (statusCode().isError) headers().asHttpHeaders().getFirst(HttpHeaders.RETRY_AFTER)?.let { response.headers.set(HttpHeaders.RETRY_AFTER, it) }
}

internal class InvalidUpstreamResponse : ResponseStatusException(HttpStatus.BAD_GATEWAY, "Invalid upstream response")

internal fun upstreamReadFailure(error: Exception): RuntimeException =
    if (error is DataBufferLimitException) error else ResponseStatusException(HttpStatus.BAD_GATEWAY, "Failed to read upstream response", error)
