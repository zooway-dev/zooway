package org.zooway.common.observability.context

import org.zooway.common.observability.AttemptRef
import reactor.core.publisher.Mono
import reactor.util.context.Context

fun Context.withAttempt(ref: AttemptRef): Context = put(AttemptRef::class.java, ref)

/** A retry or an independent subscriber can enter with a different attempt. */
fun <T : Any> Mono<T>.inAttempt(ref: AttemptRef): Mono<T> = Mono.deferContextual { context ->
    if (context.getOrDefault<AttemptRef>(AttemptRef::class.java, null) == ref) this
    else contextWrite { it.withAttempt(ref) }
}
