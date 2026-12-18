package org.zooway.common.delegation

import org.springframework.http.MediaType
import org.springframework.http.server.reactive.ServerHttpResponse
import reactor.core.publisher.Mono
import tools.jackson.databind.ObjectMapper

fun inferenceFailure(to: ServerHttpResponse, mapper: ObjectMapper, error: Throwable): Mono<Void> {
    if (to.isCommitted) return Mono.error(error)
    to.headers.remove(ProviderTaskError.HEADER)
    return inferenceError(mapper, error).write(to, mapper)
}

fun inferenceError(mapper: ObjectMapper, error: Throwable): HttpReply {
    val (status, bytes) = localError(mapper, error)
    return HttpReply(status, MediaType.APPLICATION_JSON, null, bytes)
}
