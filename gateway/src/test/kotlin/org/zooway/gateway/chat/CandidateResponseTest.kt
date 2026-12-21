package org.zooway.gateway.chat

import org.zooway.gateway.observability.GatewayAttempts
import org.zooway.gateway.routing.LimitedChatResponse
import java.time.Duration
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.reactivestreams.Publisher
import org.reactivestreams.Subscription
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.core.io.buffer.DefaultDataBufferFactory
import org.springframework.http.server.reactive.AbstractServerHttpResponse
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.core.publisher.SignalType

class CandidateResponseTest {
    @Test fun `cancellation before the first group wins over late completion`() {
        val progress = GatewayAttempts(Instant.now())
        val write = Mono.never<Void>().doOnCancel {
            progress.observePrivateGroups(Flux.empty<Int>()).subscribe()
        }
        assertEquals(true, progress.trackPrivateResponse(write).toFuture().cancel(false))
        assertEquals(true, progress.upstreamGroupsCancelled)
        assertEquals(false, progress.upstreamGroupsCompleted)
    }

    @Test fun `completion during private cancellation cannot confirm the public body`() {
        val progress = GatewayAttempts(Instant.now()).apply { streamBodyWritten = false }
        val writer = PrefetchWriter(true)
        val candidate = CandidateResponse(writer, progress) { progress.streamBodyWritten = true }
        var cleaned = false
        val groups = Publisher<Publisher<DataBuffer>> { subscriber ->
            subscriber.onSubscribe(object : Subscription {
                private var sent = false
                override fun request(n: Long) {
                    if (sent) return
                    sent = true
                    subscriber.onNext(Mono.fromSupplier { writer.bufferFactory().wrap(byteArrayOf(1)) })
                }

                override fun cancel() {
                    // Model FluxReceive draining the final read while Spring cancels the writer.
                    cleaned = true
                    subscriber.onComplete()
                }
            })
        }
        val transfer = progress.trackPrivateResponse(candidate.writeAndFlushWith(groups)).toFuture()
        assertEquals(1L, progress.upstreamGroupCount)
        assertEquals(true, transfer.cancel(false))
        assertEquals(true, cleaned)
        assertEquals(true, progress.upstreamGroupsCancelled)
        assertEquals(false, progress.upstreamGroupsCompleted)
        assertEquals(false, progress.endOfBodyEmitted)
        assertEquals(false, progress.endOfBodySubscribed)
        assertEquals(false, progress.streamBodyWritten)
        assertEquals(SignalType.CANCEL, progress.publicWriteSignal)
    }

    @Test fun `prefetch of every flush group does not prove the client writer consumed every group`() {
        for (consumeAll in listOf(false, true)) {
            var consumed = 0
            var confirmed = false
            val network = PrefetchWriter(consumeAll)
            val progress = GatewayAttempts(Instant.now())
            val candidate = CandidateResponse(network, progress, countPublicGroups = true) { confirmed = true }
            val groups = Flux.range(1, 3).map {
                Mono.fromSupplier {
                    consumed++
                    network.bufferFactory().wrap(byteArrayOf(1))
                }
            }
            candidate.writeAndFlushWith(groups).block()
            assertEquals(if (consumeAll) 3 else 1, consumed)
            assertEquals(consumeAll, confirmed)
            assertEquals(3L, progress.upstreamGroupCount)
            assertEquals(true, progress.upstreamGroupsCompleted)
            assertEquals(true, progress.endOfBodyEmitted)
            assertEquals(consumeAll, progress.endOfBodySubscribed)
            assertEquals(consumed.toLong(), progress.publicGroupsCompleted)
            assertEquals(SignalType.ON_COMPLETE, progress.publicWriteSignal)
        }
    }

    @Test fun `counting is off by default and the public writer receives the original real group`() {
        val network = PrefetchWriter(true)
        val progress = GatewayAttempts(Instant.now())
        val group = Mono.fromSupplier { network.bufferFactory().wrap(byteArrayOf(1)) }
        CandidateResponse(network, progress) {}.writeAndFlushWith(Flux.just(group)).block()
        assertEquals(true, network.firstGroup === group)
        assertEquals(true, progress.endOfBodyEmitted)
        assertEquals(true, progress.endOfBodySubscribed)
        assertEquals(-1L, progress.publicGroupsCompleted)
    }

    @Test fun `a failed inner group and the prefetched tail do not count as completed`() {
        val network = PrefetchWriter(true)
        val progress = GatewayAttempts(Instant.now())
        val candidate = CandidateResponse(network, progress, countPublicGroups = true) { error("Unexpected delivery") }
        val first = Mono.fromSupplier { network.bufferFactory().wrap(byteArrayOf(1)) }
        val failure = IllegalStateException("body read failed")
        val write = candidate.writeAndFlushWith(Flux.just(first, Mono.error<DataBuffer>(failure)))
        assertEquals(failure, assertThrows(IllegalStateException::class.java) { write.block() })
        assertEquals(1L, progress.publicGroupsCompleted)
        assertEquals(true, progress.endOfBodyEmitted)
        assertEquals(false, progress.endOfBodySubscribed)
        assertEquals(SignalType.ON_ERROR, progress.publicWriteSignal)
    }

    @Test fun `the limiter can forward two public groups from one private group`() {
        val network = PrefetchWriter(true)
        val progress = GatewayAttempts(Instant.now())
        val candidate = CandidateResponse(network, progress, groupsObservedByLimiter = true, countPublicGroups = true) {
            progress.streamBodyWritten = true
        }
        val limited = LimitedChatResponse(true, System.currentTimeMillis() + 5000) { Mono.empty() }
        val buffers = Flux.range(1, 2).map { network.bufferFactory().wrap(byteArrayOf(it.toByte())) }
        limited.response(candidate, progress).writeAndFlushWith(Flux.just(buffers)).block(Duration.ofSeconds(5))
        assertEquals(1L, progress.upstreamGroupCount)
        assertEquals(2L, progress.publicGroupsCompleted)
        assertEquals(true, progress.streamBodyWritten)
    }

    // Simulate Netty prefetching all of these groups while the first is in flight. A peer disconnect can
    // make the write return successfully after it consumed one group and dropped the queued publishers.
    private class PrefetchWriter(private val consumeAll: Boolean) : AbstractServerHttpResponse(DefaultDataBufferFactory.sharedInstance) {
        var firstGroup: Publisher<out DataBuffer>? = null
        override fun writeAndFlushWithInternal(body: Publisher<out Publisher<out DataBuffer>>): Mono<Void> =
            Flux.from(body).collectList().flatMap { pending ->
                firstGroup = pending.first()
                val groups = if (consumeAll) pending else pending.take(1)
                Flux.fromIterable(groups).concatMap { Flux.from(it).doOnNext(DataBufferUtils::release) }.then()
            }
        override fun writeWithInternal(body: Publisher<out DataBuffer>): Mono<Void> = error("Expected grouped writes")
        override fun applyHeaders() {}
        override fun applyCookies() {}
        override fun applyStatusCode() {}
        override fun <T : Any> getNativeResponse(): T = error("No native connection in this test")
    }
}
