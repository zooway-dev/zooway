package org.zooway.common.concurrency

import java.util.concurrent.atomic.AtomicReference
import reactor.core.publisher.Mono

/** One in-flight Control operation. Cancelling a waiter cannot cancel the shared work. */
class SharedControlCall {
    private val current = AtomicReference<Mono<Void>?>()

    fun run(operation: () -> Mono<Void>): Mono<Void> = Mono.defer {
        current.get()?.let { return@defer it }
        lateinit var shared: Mono<Void>
        // Release before notifying waiters: a stale response may need a new read in their continuation.
        shared = Mono.defer(operation).doOnTerminate { current.compareAndSet(shared, null) }.cache()
        current.compareAndExchange(null, shared) ?: shared
    }
}
