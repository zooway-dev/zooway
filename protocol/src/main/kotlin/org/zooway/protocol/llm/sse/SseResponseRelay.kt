package org.zooway.protocol.llm.sse

import org.zooway.common.lifecycle.InFlightCalls
import org.zooway.common.observability.AttemptRef
import org.zooway.common.observability.RuntimeEvent
import org.zooway.common.observability.context.inAttempt
import org.zooway.common.observability.context.withAttempt
import org.zooway.protocol.events.ProtocolEvents
import org.zooway.protocol.transport.InvalidUpstreamResponse
import org.zooway.protocol.transport.copyStatusAndTypeTo
import org.zooway.protocol.transport.upstreamReadFailure
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeoutException
import org.slf4j.LoggerFactory
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.http.MediaType
import org.springframework.http.server.reactive.ServerHttpResponse
import org.springframework.web.reactive.function.BodyExtractors
import org.springframework.web.reactive.function.client.ClientResponse
import org.springframework.web.util.DisconnectedClientHelper
import reactor.core.Exceptions
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.core.publisher.Sinks

internal class SseResponseRelay(
    private val attempt: AttemptRef,
    private val expiresAt: Long,
    private val shutdown: InFlightCalls,
    private val captureMode: String = "raw-frames",
    val answer: SseAnswer? = null,
    indexText: Boolean = true,
    private val cancelUpstream: Boolean = false,
    inspectBeforeCapture: Boolean = false,
) {
    val archive = SseInferenceLog(attempt, rawFrames = captureMode == "raw-frames" || captureMode == "full",
        answer = answer, indexText = indexText, captureFault = if (captureMode == "errors-only") ::isAttached else null,
        inspectBeforeCapture = inspectBeforeCapture)
    var flushPrivateHeaders = false
    @Volatile var providerAccepted = false
    var onProviderEnd: ((String) -> Unit)? = null
    private val detached = Sinks.empty<Void>()
    @Volatile private var disconnected = false
    @Volatile private var sourceCompleted = false
    fun isAttached(): Boolean = !disconnected
    @Volatile private var events: SseEventReader? = null
    val terminalReason: String? get() = events?.terminalReason

    // The upstream can outlive the cache's last downstream subscriber. Bind its IDs on the source side.
    fun completeIndependently(exchange: Mono<Void>): Mono<Void> {
        val call = if (cancelUpstream) exchange.inAttempt(attempt)
            else exchange.contextWrite { it.withAttempt(attempt) }.cache()
        return call.doOnCancel(::detach)
    }

    fun failed(reason: String) {
        if (captureMode != "errors-only" || disconnected) return
        events?.interrupted()
        val bytes = tools.jackson.databind.json.JsonMapper.shared().writeValueAsBytes(mapOf("interrupted" to true, "reason" to reason))
        org.zooway.common.observability.reporting.capture.InferenceLog.write("protocol", attempt, "protocol_error_response", 1, 0,
            bytes, 0, bytes.size, true)
    }

    fun forward(
        upstream: ClientResponse,
        downstream: ServerHttpResponse,
        maxEventBytes: Int,
        publicResponse: Boolean,
        consumeEvent: (String?, String, Boolean, Long) -> SseEventResult,
        convertedEnd: (() -> List<ByteArray>)? = null,
    ): Mono<String> {
        val reader = SseEventReader(maxEventBytes, publicResponse, { !disconnected }, archive, consumeEvent, convertedEnd)
        events = reader
        return forwardFrames(upstream, downstream, reader::accept, reader::end, { reader.endReason }) {
            upstream.copyStatusAndTypeTo(downstream, MediaType.TEXT_EVENT_STREAM_VALUE)
        }
    }

    fun forwardFrames(upstream: ClientResponse, downstream: ServerHttpResponse, read: (ByteArray, (ByteArray) -> Unit) -> Unit,
                      end: ((ByteArray) -> Unit) -> Unit, reason: () -> String, prepareHeaders: () -> Unit): Mono<String> {
        answer?.start()
        val body = upstream.body(BodyExtractors.toDataBuffers())
            .doOnSubscribe { org.zooway.common.metrics.NodeMetrics.providerStreamOpened() }
            .doFinally { org.zooway.common.metrics.NodeMetrics.providerStreamClosed() }
            .onErrorMap(Exception::class.java, ::upstreamReadFailure)
            .map(::copyAndRelease)
        // Binary EventStream completes at HTTP EOF. Only SSE has an earlier protocol end marker.
        val sseBody = if (events != null && upstream.statusCode().is2xxSuccessful) body.publish(1).refCount(1) else null
        val chunks = (sseBody ?: body)
            .map { bytes ->
                if (System.currentTimeMillis() >= expiresAt) throw TimeoutException("Protocol attempt deadline reached")
                val frames = output { emit -> read(bytes, emit) }
                if (sseBody != null && terminalReason == "done") finishHttpBody(sseBody)
                frames
            }
            .takeUntil { terminalReason != null }
            .concatMap({ it }, 0)
            .concatWith(Flux.defer { output(end) })
            .doOnComplete {
                sourceCompleted = true
                onProviderEnd?.invoke(reason())
            }
        val delivery = chunks.publish({ shared ->
            val writer = Mono.defer {
                prepareHeaders()
                val groups = shared.map { bytes ->
                    Mono.fromSupplier { downstream.bufferFactory().wrap(bytes) }
                }
                // Only the private HTTP hop sees this empty flush. Gateway still waits for actual output to commit publicly.
                downstream.writeAndFlushWith(if (flushPrivateHeaders) groups.startWith(Mono.empty<DataBuffer>()) else groups)
                    .doOnSuccess {
                        // Netty can cancel the body after a peer close and still complete the socket writer successfully.
                        if (!sourceCompleted) detach()
                    }
            }
            val write = whileAttached(writer)
            if (cancelUpstream) write else drainAfterWrite(write, shared)
        }, 1).then(Mono.fromSupplier { if (cancelUpstream && disconnected) "cancelled" else reason() })
        // This is the source subscription. A detached HTTP writer can finish while the source still has usage to read.
        return Mono.using({ shutdown.onDrain(archive::drain) }, { delivery }, { signal ->
            signal.dispose()
            archive.drain()
        })
    }

    // The SSE reader is still subscribed here. Hand the same POST to a bounded drain before
    // takeUntil cancels the reader, so the caller receives its last frame independently of HTTP EOF.
    private fun finishHttpBody(body: Flux<ByteArray>) {
        val millis = minOf(HTTP_TAIL_MILLIS, expiresAt - System.currentTimeMillis())
        if (millis <= 0) return
        var remaining = HTTP_TAIL_BYTES
        body.takeUntil { bytes ->
            remaining -= bytes.size
            remaining <= 0
        }.take(Duration.ofMillis(millis)).subscribe({}, {
            // The logical response already completed. Netty discards a broken connection.
        })
    }

    // A response decorator can subscribe to its body asynchronously. An eager drain would
    // consume its frames first. Hand off the original POST only when the writer ends.
    private fun drainAfterWrite(write: Mono<Void>, shared: Flux<ByteArray>): Mono<Void> {
        val drain = shared.then()
        return write.onErrorResume { writeError ->
            drain.onErrorMap { readError ->
                if (readError === writeError) writeError else Exceptions.multiple(writeError, readError)
            }.then(Mono.error(writeError))
        }.then(drain)
    }

    fun whileAttached(writer: Mono<Void>): Mono<Void> =
        Mono.firstWithSignal(detached.asMono(), writer.onErrorResume { error ->
            if (DisconnectedClientHelper.isClientDisconnectedException(error)) {
                detach()
                Mono.empty()
            } else {
                Mono.error(error)
            }
        })

    private fun detach() {
        val at = Instant.now()
        disconnected = true
        if (detached.tryEmitEmpty().isSuccess) {
            log.debug("sse_downstream_detached requestId={} attemptId={}", attempt.requestId(), attempt.attemptId())
            ProtocolEvents.trace(RuntimeEvent("protocol", "sse_downstream_detached", at, attempt.requestId(), attempt.attemptId()))
        }
    }

    private fun copyAndRelease(buffer: DataBuffer): ByteArray = try {
        ByteArray(buffer.readableByteCount()).also { buffer.read(it) }
    } finally {
        DataBufferUtils.release(buffer)
    }

    // Deliver any preceding complete events even if another event in the same network chunk is invalid.
    private inline fun output(read: ((ByteArray) -> Unit) -> Unit): Flux<ByteArray> {
        val ready = ArrayList<ByteArray>()
        return try {
            read(ready::add)
            Flux.fromIterable(ready)
        } catch (failure: InvalidUpstreamResponse) {
            Flux.fromIterable(ready).concatWith(Mono.error(failure))
        }
    }

    private companion object {
        const val HTTP_TAIL_BYTES = 8 * 1024
        const val HTTP_TAIL_MILLIS = 200L
        val log = LoggerFactory.getLogger(SseResponseRelay::class.java)
    }
}
