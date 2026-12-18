package org.zooway.protocol.llm

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import org.zooway.common.billing.mq.BillingMqUnavailable
import org.zooway.common.catalog.ChatApi
import org.zooway.common.config.ControlClientSettings
import org.zooway.common.config.HttpClientPools
import org.zooway.common.config.LocalDiskSettings
import org.zooway.common.config.LogReportingSettings
import org.zooway.common.config.NodeSettings
import org.zooway.common.delegation.PREPAID_MAX_OUTPUT_HEADER
import org.zooway.common.lifecycle.InFlightCalls
import org.zooway.common.observability.AttemptRef
import org.zooway.protocol.TestProviders
import org.zooway.protocol.catalog.UpstreamAuth
import org.zooway.protocol.catalog.UpstreamEndpoint
import org.zooway.protocol.config.ProtocolBodySettings
import org.zooway.protocol.llm.dialect.OpenAiChatClient
import org.zooway.protocol.llm.dialect.OpenAiChatTokenUsage
import org.zooway.protocol.llm.sse.SseEventResult
import org.zooway.protocol.llm.sse.SseResponseRelay
import org.zooway.protocol.llm.transport.ChatExecution
import org.zooway.protocol.llm.transport.NativeChatTransport
import org.zooway.protocol.llm.transport.PrepaidRequestRejected
import org.zooway.protocol.transport.OutboundHeaders
import org.zooway.protocol.transport.ProviderHttpClients
import org.zooway.protocol.transport.UpstreamProxy
import java.io.IOException
import java.net.URI
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.reactivestreams.Publisher
import org.slf4j.LoggerFactory
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.core.io.buffer.DefaultDataBufferFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.client.reactive.ReactorClientHttpConnector
import org.springframework.http.server.reactive.AbstractServerHttpResponse
import org.springframework.http.server.reactive.ServerHttpResponse
import org.springframework.http.server.reactive.ServerHttpResponseDecorator
import org.springframework.util.unit.DataSize
import org.springframework.web.reactive.function.client.ClientResponse
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.core.publisher.Sinks
import reactor.netty.http.client.HttpClient
import reactor.netty.http.server.HttpServer
import reactor.netty.resources.ConnectionProvider
import tools.jackson.databind.json.JsonMapper

class SseResponseRelayTest {
    @Test fun `losing MQ admission after attempt_started still sends exactly that provider POST`() {
        val mapper = JsonMapper.shared()
        val environment = StandardEnvironment().also {
            it.propertySources.addFirst(MapPropertySource("test", mapOf("ZOOWAY_LOG_REPORT_TOKEN" to "x".repeat(32))))
        }
        val pools = HttpClientPools(environment)
        val requestId = UUID.randomUUID().toString()
        val order = CopyOnWriteArrayList<String>()
        val finished = CompletableFuture<Unit>()
        val billing = LoggerFactory.getLogger("org.zooway.events.billing") as Logger
        val level = billing.level
        val receipts = object : AppenderBase<ILoggingEvent>() {
            override fun append(event: ILoggingEvent) {
                val receipt = mapper.readTree(event.formattedMessage)
                if (receipt.path("requestId").asString() != requestId) return
                val kind = receipt.path("event").asString()
                order.add(kind)
                if (kind == "attempt_finished") finished.complete(Unit)
            }
        }
        val builder = WebClient.builder().exchangeFunction {
            order.add("provider")
            Mono.just(ClientResponse.create(HttpStatus.OK).header(HttpHeaders.CONTENT_TYPE, "text/event-stream")
                .body("data: [DONE]\n\n").build())
        }
        val size = DataSize.ofMegabytes(1)
        val clients = ProviderHttpClients(pools, builder, ProtocolBodySettings(size, size)) {
            order.add("check")
            if ("attempt_started" in order) throw BillingMqUnavailable()
        }
        val uri = URI.create("http://127.0.0.1")
        val timeout = Duration.ofSeconds(5)
        val reporting = LogReportingSettings(environment, ControlClientSettings(uri, "", timeout, timeout), LocalDiskSettings(environment))
        val node = NodeSettings("protocol", "protocol", "test", "remote", false, "", timeout, 4)
        val transport = NativeChatTransport(clients, mapper, InFlightCalls(node), reporting)
        val endpoint = UpstreamEndpoint("ep", "fixture", "model", null, uri, "AWS", OutboundHeaders.compile("ep", emptyMap(), emptyMap()),
            UpstreamProxy(), UpstreamAuth.AWS_SIGV4, null, authProvider = TestProviders.credentials.provider(UpstreamAuth.AWS_SIGV4))
        val headers = HttpHeaders().also { it.set(PREPAID_MAX_OUTPUT_HEADER, "16") }
        fun send(attemptId: String) = OpenAiChatClient(transport).execute(mapper.createObjectNode().put("stream", true), RecordingResponse(),
            ChatExecution(endpoint, AttemptRef(requestId, attemptId), System.currentTimeMillis() + timeout.toMillis(),
                headers, OpenAiChatTokenUsage(), "model", ChatApi.CHAT_COMPLETIONS))
        try {
            receipts.start()
            billing.addAppender(receipts)
            billing.level = Level.INFO
            send("first").block(timeout)
            finished.get(timeout.toMillis(), TimeUnit.MILLISECONDS)
            assertEquals(listOf("check", "attempt_started", "provider", "attempt_finished"), order.toList())
            val rejected = assertThrows(PrepaidRequestRejected::class.java) { send("second").block(timeout) }
            assertTrue(rejected.cause is BillingMqUnavailable)
            assertThrows(BillingMqUnavailable::class.java) { clients.clientFor(endpoint.proxy).get().uri(uri).retrieve().toBodilessEntity().block(timeout) }
            assertEquals(listOf("check", "check"), order.drop(4))
        } finally {
            billing.level = level
            billing.detachAppender(receipts)
            receipts.stop()
            pools.close()
        }
    }

    @Test fun `delaying the body subscription or HTTP commit keeps every frame through the terminating signal`() {
        for (flushHeaders in listOf(false, true)) {
            verifyDelayedWriter(flushHeaders, delaySubscription = true)
            verifyDelayedWriter(flushHeaders, delaySubscription = false)
        }
    }

    private fun verifyDelayedWriter(flushHeaders: Boolean, delaySubscription: Boolean) {
        val readyToWrite = Sinks.empty<Void>()
        val response = RecordingResponse()
        val writer = if (delaySubscription) DeferredWriter(response, readyToWrite.asMono()) else response.also {
            it.beforeCommit { readyToWrite.asMono() }
        }
        val source = Sinks.many().unicast().onBackpressureBuffer<DataBuffer>()
        val subscriptions = AtomicInteger()
        val upstream = source.asFlux().doOnSubscribe { subscriptions.incrementAndGet() }
        val result = forwardSse(upstream, writer, newRelay(flushHeaders)).toFuture()

        for (frame in frames) source.emitNext(buffer(frame), Sinks.EmitFailureHandler.FAIL_FAST)
        source.emitComplete(Sinks.EmitFailureHandler.FAIL_FAST)
        assertFalse(result.isDone)
        readyToWrite.emitEmpty(Sinks.EmitFailureHandler.FAIL_FAST)

        assertEquals("done", result.get(2, TimeUnit.SECONDS))
        assertEquals(frames, response.written, "flushHeaders=$flushHeaders delaySubscription=$delaySubscription")
        assertEquals(1, subscriptions.get())
    }

    @Test fun `client cancellation transfers demand to billing until the original POST reports its final usage`() {
        val source = Sinks.many().unicast().onBackpressureBuffer<DataBuffer>()
        val subscriptions = AtomicInteger()
        val relay = newRelay(false)
        val upstream = source.asFlux().doOnSubscribe { subscriptions.incrementAndGet() }
        val received = mutableListOf<String>()
        val response = RecordingResponse()
        val terminal = Sinks.one<String>()
        val operation = forward(relay, upstream, response, received).doOnNext { terminal.tryEmitValue(it) }
        val publicRequest = relay.completeIndependently(operation.then()).subscribe()
        source.emitNext(buffer(frames.first()), Sinks.EmitFailureHandler.FAIL_FAST)
        publicRequest.dispose()
        for (frame in frames.drop(1)) source.emitNext(buffer(frame), Sinks.EmitFailureHandler.FAIL_FAST)
        source.emitComplete(Sinks.EmitFailureHandler.FAIL_FAST)

        assertEquals("done", terminal.asMono().block(Duration.ofSeconds(2)))
        assertEquals(frames, received)
        assertEquals(listOf(frames.first()), response.written)
        assertEquals(1, subscriptions.get())
    }

    @Test fun `a provider failure reaches the writer and the operation without waiting for the deadline`() {
        val source = Sinks.many().unicast().onBackpressureBuffer<DataBuffer>()
        val response = RecordingResponse()
        val result = forward(newRelay(false), source.asFlux(), response).toFuture()
        source.emitNext(buffer(frames.first()), Sinks.EmitFailureHandler.FAIL_FAST)
        val error = IOException("provider body ended unexpectedly")
        source.emitError(error, Sinks.EmitFailureHandler.FAIL_FAST)
        val failure = assertThrows(ExecutionException::class.java) { result.get(2, TimeUnit.SECONDS) }.cause as ResponseStatusException
        assertEquals(HttpStatus.BAD_GATEWAY, failure.statusCode)
        assertSame(error, failure.cause)
        assertEquals(listOf(frames.first()), response.written)
    }

    @Test fun `off mode cancels the provider immediately when the client leaves`() {
        val source = Sinks.many().unicast().onBackpressureBuffer<DataBuffer>()
        val cancelled = Sinks.empty<Void>()
        val upstream = source.asFlux().doOnCancel { cancelled.tryEmitEmpty() }
        val relay = newRelay(false, cancelUpstream = true)
        val response = RecordingResponse()
        val call = relay.completeIndependently(forwardSse(upstream, response, relay).then()).subscribe()
        source.emitNext(buffer(frames.first()), Sinks.EmitFailureHandler.FAIL_FAST)
        call.dispose()
        assertTrue(cancelled.asMono().toFuture().isDone)
        assertEquals(listOf(frames.first()), response.written)
    }

    @Test fun `done completes the caller before HTTP EOF and lets the same POST finish naturally`() {
        for (off in listOf(false, true)) {
            val source = Sinks.many().unicast().onBackpressureBuffer<DataBuffer>()
            val cancelled = Sinks.empty<Void>()
            val subscriptions = AtomicInteger()
            val body = source.asFlux().doOnSubscribe { subscriptions.incrementAndGet() }
                .doOnCancel { cancelled.tryEmitEmpty() }
            val response = RecordingResponse()
            val result = forwardSse(body, response, newRelay(true, off)).toFuture()
            for (frame in frames) source.emitNext(buffer(frame), Sinks.EmitFailureHandler.FAIL_FAST)

            assertEquals("done", result.getNow(null))
            assertEquals(frames, response.written)
            assertFalse(cancelled.asMono().toFuture().isDone)
            source.emitNext(buffer("ignored HTTP tail"), Sinks.EmitFailureHandler.FAIL_FAST)
            source.emitComplete(Sinks.EmitFailureHandler.FAIL_FAST)
            assertFalse(cancelled.asMono().toFuture().isDone)
            assertEquals(1, subscriptions.get())
            assertEquals(frames, response.written)
        }
    }

    @Test fun `a stalled or excessive tail closes the provider connection after the client finished`() {
        for (excessive in listOf(false, true)) {
            val source = Sinks.many().unicast().onBackpressureBuffer<DataBuffer>()
            val cancellation = CompletableFuture<Void>()
            val body = source.asFlux().doOnCancel { cancellation.complete(null) }
            val reply = forwardSse(body, RecordingResponse(), newRelay(true)).toFuture()
            source.emitNext(buffer(frames.last()), Sinks.EmitFailureHandler.FAIL_FAST)
            assertEquals("done", reply.getNow(null))
            if (excessive) {
                source.emitNext(buffer("x".repeat(8192)), Sinks.EmitFailureHandler.FAIL_FAST)
                assertTrue(cancellation.isDone)
            }
            cancellation.get(2, TimeUnit.SECONDS)
        }
    }

    @Test fun `two WebClient requests use one HTTP connection when the provider waits for the first caller to finish`() {
        val calls = AtomicInteger()
        val channels = ConcurrentHashMap.newKeySet<String>()
        val firstHttpEnd = Sinks.empty<Void>()
        val server = HttpServer.create().host("127.0.0.1").port(0).handle { _, res ->
            res.withConnection { channels.add(it.channel().id().asLongText()) }
            val end = if (calls.incrementAndGet() == 1) firstHttpEnd.asMono() else Mono.empty()
            val done = Mono.fromSupplier { res.alloc().buffer().writeBytes(frames.last().encodeToByteArray()) }
            res.send(done.concatWith(end.then(Mono.empty())), { true })
        }.bindNow()
        val pool = ConnectionProvider.create("sse-reuse-test", 1)
        try {
            val client = WebClient.builder().clientConnector(ReactorClientHttpConnector(HttpClient.create(pool))).build()
            repeat(2) {
                val reply = RecordingResponse()
                val result = client.get().uri("http://127.0.0.1:${server.port()}/").exchangeToMono { upstream ->
                    forwardSse(upstream, reply, newRelay(true))
                }.doOnSuccess { firstHttpEnd.tryEmitEmpty() }.block(Duration.ofSeconds(5))
                assertEquals("done", result)
                assertEquals(listOf(frames.last()), reply.written)
            }
            assertEquals(2, calls.get())
            assertEquals(1, channels.size)
        } finally {
            firstHttpEnd.tryEmitEmpty()
            pool.disposeLater().block(Duration.ofSeconds(5))
            server.disposeNow()
        }
    }

    private fun forwardSse(source: Flux<DataBuffer>, response: ServerHttpResponse, relay: SseResponseRelay): Mono<String> =
        forwardSse(ClientResponse.create(HttpStatus.OK).body(source).build(), response, relay)

    private fun forwardSse(upstream: ClientResponse, response: ServerHttpResponse, relay: SseResponseRelay): Mono<String> =
        relay.forward(upstream, response, 8192, true,
            { _, data, _, _ -> SseEventResult(reason = if (data == "[DONE]") "done" else null) })

    private fun newRelay(flushHeaders: Boolean, cancelUpstream: Boolean = false): SseResponseRelay {
        val settings = NodeSettings("protocol", "protocol", "test", "remote", false, "", Duration.ofSeconds(15), 4)
        return SseResponseRelay(AttemptRef("request", "attempt"), Long.MAX_VALUE, InFlightCalls(settings), "none",
            cancelUpstream = cancelUpstream)
            .also { it.flushPrivateHeaders = flushHeaders }
    }

    private fun forward(relay: SseResponseRelay, source: Flux<DataBuffer>, response: ServerHttpResponse,
                        received: MutableList<String> = mutableListOf()): Mono<String> {
        val upstream = ClientResponse.create(HttpStatus.OK).body(source).build()
        return relay.forwardFrames(upstream, response, { bytes, emit ->
            received.add(bytes.decodeToString())
            emit(bytes)
        }, {}, { "done" }, {})
    }

    private class DeferredWriter(target: ServerHttpResponse, private val gate: Mono<Void>) : ServerHttpResponseDecorator(target) {
        override fun writeAndFlushWith(body: Publisher<out Publisher<out DataBuffer>>): Mono<Void> =
            gate.then(Mono.defer { delegate.writeAndFlushWith(body) })
    }

    private class RecordingResponse : AbstractServerHttpResponse(DefaultDataBufferFactory.sharedInstance) {
        val written = mutableListOf<String>()

        override fun writeAndFlushWithInternal(body: Publisher<out Publisher<out DataBuffer>>): Mono<Void> =
            writeWithInternal(Flux.from(body).concatMap { it })

        override fun writeWithInternal(body: Publisher<out DataBuffer>): Mono<Void> = Flux.from(body).doOnNext { buffer ->
            try {
                written.add(buffer.toString(Charsets.UTF_8))
            } finally {
                DataBufferUtils.release(buffer)
            }
        }.then()

        override fun applyStatusCode() {}
        override fun applyHeaders() {}
        override fun applyCookies() {}
        override fun <T : Any> getNativeResponse(): T = error("No native socket in this test")
    }

    private companion object {
        val frames = listOf("data: output\n\n", "data: usage\n\n", "data: [DONE]\n\n")
        fun buffer(frame: String): DataBuffer = DefaultDataBufferFactory.sharedInstance.wrap(frame.encodeToByteArray())
    }
}
