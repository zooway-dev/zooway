package org.zooway.gateway.chat

import org.zooway.common.catalog.rewrite.HeaderRewrites
import org.zooway.common.delegation.ATTEMPT_RESULT_HEADER
import org.zooway.common.delegation.STREAM_RESULT_HEADER
import org.zooway.common.delegation.FAILOVER_HEADER
import org.zooway.common.delegation.PROVIDER_HTTP_ERROR
import org.zooway.common.delegation.UNEXPECTED_EVENT_STREAM
import org.zooway.common.routing.ChannelRouting
import org.zooway.gateway.observability.GatewayAttempts
import org.reactivestreams.Publisher
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.server.reactive.AbstractServerHttpResponse
import org.springframework.http.server.reactive.ServerHttpResponse
import org.springframework.http.server.reactive.ServerHttpResponseDecorator
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.core.publisher.SignalType

/** Keeps this attempt's status, headers and commit callbacks separate until its result is known. */
internal class CandidateResponse(private val downstream: ServerHttpResponse, private val progress: GatewayAttempts? = null,
                                 private val groupsObservedByLimiter: Boolean = false,
                                 private val countPublicGroups: Boolean = false,
                                 private val rewrite: HeaderRewrites? = null,
                                 private val onBodyWritten: ((CandidateResponse) -> Unit)? = null) :
    AbstractServerHttpResponse(downstream.bufferFactory(), HttpHeaders.copyOf(downstream.headers)) {
    private var retry = false
    @Volatile private var bodyEnded = false

    init {
        statusCode = downstream.statusCode
        cookies.addAll(downstream.cookies)
    }

    fun retryBeforeCommit(nonStreaming: Boolean, statuses: Set<Int>, reserveNext: () -> Mono<Boolean>) {
        beforeCommit {
            val eligible = headers.getFirst(ChannelRouting.OUTCOME) != ChannelRouting.Cause.CONTENT.name &&
                when (headers.getFirst(FAILOVER_HEADER)) {
                    UNEXPECTED_EVENT_STREAM -> nonStreaming && statusCode == HttpStatus.BAD_GATEWAY
                    PROVIDER_HTTP_ERROR -> statusCode?.value() in statuses
                    else -> false
                }
            if (eligible && !downstream.isCommitted) reserveNext().doOnNext { retry = it }.then() else Mono.empty()
        }
    }

    override fun applyStatusCode() {
        if (!retry) downstream.statusCode = statusCode
    }

    override fun applyHeaders() {
        if (retry) return
        downstream.headers.clear()
        downstream.headers.putAll(headers)
        rewrite?.deliverResponse(downstream.headers, statusCode?.is2xxSuccessful == true && !headers.containsHeader(FAILOVER_HEADER))
        downstream.headers.remove(FAILOVER_HEADER)
        downstream.headers.remove(ATTEMPT_RESULT_HEADER)
        downstream.headers.remove(STREAM_RESULT_HEADER)
        if (downstream.headers.containsHeader(HttpHeaders.TRAILER)) {
            val remaining = downstream.headers.getValuesAsList(HttpHeaders.TRAILER).filterNot { it.equals(STREAM_RESULT_HEADER, true) }
            if (remaining.isEmpty()) downstream.headers.remove(HttpHeaders.TRAILER) else downstream.headers.put(HttpHeaders.TRAILER, remaining)
        }
        downstream.headers.remove(org.zooway.common.delegation.PROVIDER_ACCEPTED_HEADER)
        downstream.headers.remove(ChannelRouting.OUTCOME)
    }

    override fun applyCookies() {
        if (retry) return
        downstream.cookies.clear()
        downstream.cookies.addAll(cookies)
    }

    override fun <T : Any> getNativeResponse(): T = ServerHttpResponseDecorator.getNativeResponse(downstream)

    // Spring assembles the write before running its commit actions; choose the destination on subscription.
    override fun writeWithInternal(body: Publisher<out DataBuffer>): Mono<Void> = Mono.defer {
        when {
            retry -> discard(body)
            onBodyWritten == null -> downstream.writeWith(body)
            else -> confirmWrite(downstream.writeWith(Flux.from(body).concatWith(endOfBody())))
        }
    }

    override fun writeAndFlushWithInternal(body: Publisher<out Publisher<out DataBuffer>>): Mono<Void> = Mono.defer {
        when {
            retry -> discard(Flux.from(body).concatMap { it })
            onBodyWritten == null -> downstream.writeAndFlushWith(body)
            else -> {
                val groups: Flux<Publisher<out DataBuffer>> =
                    if (progress != null && !groupsObservedByLimiter) progress.observePrivateGroups(body) else Flux.from(body)
                val write = confirmWrite(downstream.writeAndFlushWith(withEndGroup(groups)))
                if (progress == null) write else write.doOnEach {
                    if (it.isOnComplete || it.isOnError) progress.publicWriteSignal = it.type
                }.doOnCancel { progress.publicWriteSignal = SignalType.CANCEL }
            }
        }
    }

    private fun withEndGroup(groups: Flux<Publisher<out DataBuffer>>): Flux<Publisher<out DataBuffer>> {
        val tail = endOfBody()
        val state = progress ?: return groups.concatWith(Mono.just(tail))
        val observed: Flux<Publisher<out DataBuffer>> = if (countPublicGroups) {
            state.publicGroupsCompleted = 0
            // sendGroups consumes its inners serially. Count completion before it advances; exclude the tail.
            val completed = Runnable { state.publicGroupsCompleted++ }
            groups.map { group -> Flux.from(group).doOnComplete(completed) }
        } else groups
        // Only a normal private end can authorize the final group, never cancellation cleanup.
        return observed.concatWith(Mono.fromSupplier {
            if (state.upstreamGroupsCompleted) tail.also { state.endOfBodyEmitted = true } else null
        })
    }

    // Reactor Netty's sendGroups prefetches 32 groups. It subscribes to this empty final group only
    // after consuming every preceding group's buffers, even if their outer publisher finished sooner.
    private fun endOfBody(): Mono<DataBuffer> = Mono.defer {
        bodyEnded = true
        progress?.endOfBodySubscribed = true
        Mono.empty()
    }

    // A public writer can also complete after cancelling its body on client disconnect.
    private fun confirmWrite(write: Mono<Void>): Mono<Void> = write.doOnSuccess { if (bodyEnded) onBodyWritten?.invoke(this) }

    override fun setComplete(): Mono<Void> = super.setComplete().then(Mono.defer {
        if (retry) Mono.empty() else downstream.setComplete()
    })

    private fun discard(body: Publisher<out DataBuffer>): Mono<Void> =
        Flux.from(body).doOnNext(DataBufferUtils::release).then()
}
