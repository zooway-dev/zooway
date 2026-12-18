package org.zooway.protocol.lifecycle

import java.time.Duration
import java.util.concurrent.TimeoutException
import reactor.core.publisher.Mono

internal fun <T : Any> Mono<T>.untilAttemptDeadline(expiresAt: Long): Mono<T> = Mono.defer {
    val remaining = expiresAt - System.currentTimeMillis()
    if (remaining <= 0) Mono.error(TimeoutException("Protocol attempt deadline reached"))
    else timeout(Duration.ofMillis(remaining))
}
