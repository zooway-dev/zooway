package org.zooway.gateway.control

import org.zooway.common.observability.AttemptRef
import org.springframework.web.reactive.function.client.ClientRequest
import org.springframework.web.reactive.function.client.ExchangeFilterFunction
import reactor.core.publisher.Mono

/** Install only on private Control clients. Provider requests have their own header contract. */
internal val controlRequestTrace = ExchangeFilterFunction { request, next ->
    Mono.deferContextual { context ->
        val ref = context.getOrDefault<AttemptRef>(AttemptRef::class.java, null)
        if (ref == null) next.exchange(request) else next.exchange(ClientRequest.from(request).headers {
            it.set("X-Request-Id", ref.requestId())
            it.set("X-Attempt-Id", ref.attemptId())
        }.build())
    }
}
