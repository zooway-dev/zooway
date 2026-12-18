package org.zooway.gateway.routing

import org.reactivestreams.Publisher
import org.reactivestreams.Subscription
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.http.server.reactive.ServerHttpResponse
import org.springframework.http.server.reactive.ServerHttpResponseDecorator
import org.springframework.web.util.DisconnectedClientHelper
import reactor.core.publisher.BaseSubscriber
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.core.publisher.MonoSink
import reactor.core.publisher.Operators
import reactor.core.publisher.Sinks
import reactor.util.context.Context
import java.time.Duration

/** Observe the original SCG groups before the concurrency limiter re-emits individual buffers. */
internal interface PrivateResponseGroupObserver {
    fun <T : Any> observePrivateGroups(body: Publisher<out T>): Flux<T>
}

/** A limited Protocol call may keep its provider and customer slots after the public SSE connection closes. */
internal class LimitedChatResponse(val streaming: Boolean, private val deadline: Long, onFinished: () -> Mono<Void>) {
    private val detached = Sinks.empty<Void>()
    // A complete supplier refusal is known before the HTTP writer finishes. Both paths acknowledge the same release.
    val finished: Mono<Void> = Mono.defer(onFinished).cache()

    fun execute(source: Mono<Void>, cancelUpstream: Boolean = false): Mono<Void> {
        if (cancelUpstream) return Mono.usingWhen(Mono.just(this), { source }, { finished }, { _, _ -> finished }, { finished })
        val call = source.then(finished)
        if (!streaming) return call
        // Keep this single dispatch alive when the public writer leaves. An interrupted private hop has
        // unknown execution status. The permit's deadline remains the authority in that case.
        return Mono.deferContextual { context ->
            call.contextWrite(context).timeout(Duration.ofMillis((deadline - System.currentTimeMillis()).coerceAtLeast(1)))
                .cache().doOnCancel { detached.tryEmitEmpty() }
        }
    }

    fun response(target: ServerHttpResponse, progress: PrivateResponseGroupObserver? = null): ServerHttpResponse {
        if (!streaming) return target
        return object : ServerHttpResponseDecorator(target) {
            override fun writeWith(body: Publisher<out DataBuffer>): Mono<Void> =
                forward(Flux.from(body), target::writeWith)

            override fun writeAndFlushWith(body: Publisher<out Publisher<out DataBuffer>>): Mono<Void> {
                val groups = progress?.observePrivateGroups(body) ?: Flux.from(body)
                return forward(groups.concatMap({ it }, 0)) { data -> target.writeAndFlushWith(data.map { Mono.just(it) }) }
            }
        }
    }

    private fun forward(body: Flux<out DataBuffer>, write: (Flux<DataBuffer>) -> Mono<Void>): Mono<Void> =
        Mono.deferContextual { context ->
            val relay = LimitedResponseBody(Context.of(context))
            val writer = Mono.defer { write(relay.outgoing) }.takeUntilOther(detached.asMono())
                .onErrorResume(DisconnectedClientHelper::isClientDisconnectedException) { Mono.empty() }
                .doFinally { relay.stopWriting() }
            Mono.whenDelayError(writer, Mono.create<Void> { relay.read(body, it) })
        }
}

/** Pass each pooled buffer to a single owner. Demand comes from the HTTP writer until it disconnects. */
private class LimitedResponseBody(private val context: Context) : BaseSubscriber<DataBuffer>() {
    private val demand = Operators.DeferredSubscription()
    private val channel = Sinks.many().unicast().onBackpressureBuffer<DataBuffer>()
    val outgoing: Flux<DataBuffer> = channel.asFlux().doOnRequest(demand::request)
        .doOnDiscard(DataBuffer::class.java, DataBufferUtils::release)
    @Volatile private var draining = false
    private lateinit var terminal: MonoSink<Void>

    fun read(source: Flux<out DataBuffer>, done: MonoSink<Void>) {
        terminal = done
        done.onCancel { demand.cancel() }
        source.subscribe(this)
    }

    fun stopWriting() {
        draining = true
        demand.request(Long.MAX_VALUE)
    }

    override fun currentContext(): Context = context
    override fun hookOnSubscribe(subscription: Subscription) { demand.set(subscription) }
    override fun hookOnNext(buffer: DataBuffer) {
        if (draining || channel.tryEmitNext(buffer).isFailure) DataBufferUtils.release(buffer)
    }

    override fun hookOnComplete() {
        channel.tryEmitComplete()
        terminal.success()
    }

    override fun hookOnError(error: Throwable) {
        channel.tryEmitError(error)
        terminal.error(error)
    }
}
