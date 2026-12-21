package org.zooway.gateway.chat

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.zooway.gateway.observability.GatewayAttempts
import org.zooway.gateway.observability.GatewayRequestLifecycle
import org.zooway.common.config.NodeSettings
import org.zooway.common.lifecycle.InFlightCalls
import java.time.Duration
import io.netty.channel.ChannelOption
import io.netty.channel.FixedRecvByteBufAllocator
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.cloud.gateway.config.HttpClientProperties
import org.springframework.cloud.gateway.filter.NettyRoutingFilter
import org.springframework.cloud.gateway.filter.NettyWriteResponseFilter
import org.springframework.cloud.gateway.filter.headers.HttpHeadersFilter
import org.springframework.cloud.gateway.route.Route
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils
import org.springframework.http.MediaType
import org.springframework.http.codec.ServerCodecConfigurer
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter
import org.springframework.web.server.adapter.DefaultServerWebExchange
import org.springframework.web.server.i18n.AcceptHeaderLocaleContextResolver
import org.springframework.web.server.session.DefaultWebSessionManager
import reactor.core.publisher.Mono
import reactor.core.publisher.SignalType
import reactor.core.publisher.Sinks
import reactor.netty.http.client.HttpClient
import reactor.netty.http.server.HttpServer
import tools.jackson.databind.json.JsonMapper

class RemoteSseTailTest {
    private val first = "data: " + "a".repeat(173) + "\n\n"
    private val second = "data: " + "b".repeat(298) + "\n\n"
    private val terminal = "data: [DONE]\n\n"
    private val headersRead = CountDownLatch(1)
    private val prefixRead = CountDownLatch(1)
    private val finished = CountDownLatch(1)
    private val writerFinished = AtomicBoolean()
    private val progress = GatewayAttempts(Instant.now()).apply { streamBodyWritten = false }
    private val deadline = Sinks.one<Long>()
    private val observed = CountDownLatch(1)
    private val calls = InFlightCalls(NodeSettings("gateway", "gateway", "g1", "remote", false, "", Duration.ofSeconds(15), 4))
    private val lifecycle = GatewayRequestLifecycle(null, JsonMapper.builder().build(), calls)

    @Test fun `remote relay completes the chunked response when the private read splits DONE after 512 bytes`() {
        checkSplit(privatePrefixBytes = 512, publicBodyBytes = 496)
    }

    @Test fun `public DONE can arrive before the private zero chunk and completion still reaches the client`() {
        val logs = sseWarnings { checkSplit(privatePrefixBytes = null, publicBodyBytes = 501) }
        assertTrue(logs.isEmpty())
        assertEquals(true, progress.streamBodyWritten)
        assertTrue(progress.upstreamGroupsCompleted)
        assertTrue(progress.endOfBodyEmitted)
        assertTrue(progress.endOfBodySubscribed)
        assertEquals(progress.upstreamGroupCount, progress.publicGroupsCompleted)
        assertEquals(SignalType.ON_COMPLETE, progress.publicWriteSignal)
    }

    @Test fun `deadline after public DONE reports the missing private end without assuming a public write failure`() {
        val logs = sseWarnings {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { provider ->
                Executors.newVirtualThreadPerTaskExecutor().use { worker ->
                    val gateway = HttpServer.create().host("127.0.0.1").port(0).handle(forwarder(provider.localPort)).bindNow()
                    val upstream = worker.submit { respondInTwoReads(provider, null, holdEnd = true) }
                    try { triggerDeadlineAfterDone(gateway.port()) }
                    finally { finished.countDown(); gateway.disposeNow() }
                    upstream.get(5, TimeUnit.SECONDS)
                }
            }
        }
        val line = logs.single()
        for (field in listOf("requestId=${progress.current.requestId()}", "attemptId=${progress.current.attemptId()}",
            "deadlineReached=true", "upstreamGroupsCompleted=false", "upstreamGroupsErrored=false",
            "upstreamGroupsCancelled=true", "endOfBodyEmitted=false", "endOfBodySubscribed=false",
            "publicGroupsCompleted=${progress.publicGroupsCompleted}", "publicWriteSignal=CANCEL"))
            assertTrue(field in line, line)
        assertTrue(progress.upstreamGroupCount > 0)
        assertEquals(progress.upstreamGroupCount, progress.publicGroupsCompleted)
        assertEquals(false, progress.streamBodyWritten)
    }

    private fun triggerDeadlineAfterDone(port: Int) {
        Socket("127.0.0.1", port).use { client ->
            client.soTimeout = 5000
            client.getOutputStream().write("GET /stream HTTP/1.1\r\nHost: localhost\r\n\r\n".encodeToByteArray())
            val input = client.getInputStream().buffered()
            assertEquals("HTTP/1.1 200 OK", readHeaders(input))
            val body = ByteArrayOutputStream()
            while (body.size() < 501) {
                val size = line(input).toInt(16)
                assertTrue(size > 0)
                body.write(input.readNBytes(size))
                assertEquals("", line(input))
            }
            assertEquals(first + second + terminal, body.toString(Charsets.UTF_8))
            deadline.tryEmitValue(1)
            assertTrue(observed.await(5, TimeUnit.SECONDS))
        }
    }

    private fun sseWarnings(test: () -> Unit): List<String> {
        val logger = LoggerFactory.getLogger(GatewayRequestLifecycle::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            test()
            assertTrue(observed.await(5, TimeUnit.SECONDS))
            return appender.list.map { it.formattedMessage }.filter { it.startsWith("gateway_sse_incomplete ") }
        } finally { logger.detachAppender(appender); appender.stop() }
    }

    private fun checkSplit(privatePrefixBytes: Int?, publicBodyBytes: Int) {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { provider ->
            provider.soTimeout = 5000
            Executors.newVirtualThreadPerTaskExecutor().use { worker ->
                val gateway = HttpServer.create().host("127.0.0.1").port(0).handle(forwarder(provider.localPort)).bindNow()
                // Start the mock's accept timeout after cold framework initialization has finished.
                val upstream = worker.submit { respondInTwoReads(provider, privatePrefixBytes) }
                try {
                    checkPublicResponse(gateway.port(), publicBodyBytes)
                } finally {
                    finished.countDown()
                    gateway.disposeNow()
                }
                upstream.get(5, TimeUnit.SECONDS)
            }
        }
    }

    private fun forwarder(port: Int): ReactorHttpHandlerAdapter {
        val url = URI("http://127.0.0.1:$port/stream")
        val route = Route.async().id("private-protocol").uri(url).predicate { true }.build()
        val filters = object : ObjectProvider<List<HttpHeadersFilter>> {
            override fun getIfAvailable(): List<HttpHeadersFilter> = emptyList()
        }
        val http = HttpClient.newConnection().option(ChannelOption.RECVBUF_ALLOCATOR, FixedRecvByteBufAllocator(512))
            .doOnResponse { _, _ -> headersRead.countDown() }
        val forward = NettyRoutingFilter(http, filters, HttpClientProperties())
        val writer = NettyWriteResponseFilter(listOf(MediaType.TEXT_EVENT_STREAM), filters)
        val codecs = ServerCodecConfigurer.create()
        return ReactorHttpHandlerAdapter { request, response ->
            if (request.path.value() == "/next") {
                response.setComplete()
            } else {
                val candidate = CandidateResponse(response, progress, countPublicGroups = true) {
                    progress.streamBodyWritten = true
                    writerFinished.set(true)
                }
                val exchange = DefaultServerWebExchange(request, candidate, DefaultWebSessionManager(), codecs, AcceptHeaderLocaleContextResolver())
                candidate.beforeCommit {
                    progress.observeChannels(exchange.getAttribute(ServerWebExchangeUtils.CLIENT_RESPONSE_CONN_ATTR), response)
                    Mono.empty()
                }
                exchange.attributes[ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR] = route
                exchange.attributes[ServerWebExchangeUtils.GATEWAY_REQUEST_URL_ATTR] = url
                val transfer = writer.filter(exchange) { forward.filter(it) { Mono.empty() } }
                progress.trackPrivateResponse(transfer)
                    .timeout(deadline.asMono(), Mono.defer {
                        progress.deadlineReached = true
                        Mono.error(TimeoutException("Gateway request deadline reached"))
                    }).doFinally { signal -> lifecycle.reportIncompleteSse(progress, response, signal); observed.countDown() }
            }
        }
    }

    private fun respondInTwoReads(server: ServerSocket, privatePrefixBytes: Int?, holdEnd: Boolean = false) {
        val chunks = listOf(first, second, terminal).joinToString("") { "${it.length.toString(16)}\r\n$it\r\n" }
        val wire = (chunks + "0\r\n\r\n").encodeToByteArray()
        val splitAt = privatePrefixBytes ?: chunks.length
        server.accept().use { socket ->
            socket.soTimeout = 5000
            val input = socket.getInputStream().buffered()
            readHeaders(input)
            val out = socket.getOutputStream()
            out.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nTransfer-Encoding: chunked\r\n\r\n".encodeToByteArray())
            assertTrue(headersRead.await(5, TimeUnit.SECONDS))
            out.write(wire, 0, splitAt)
            if (holdEnd) {
                assertTrue(finished.await(5, TimeUnit.SECONDS))
                return
            }
            assertTrue(prefixRead.await(5, TimeUnit.SECONDS))
            out.write(wire, splitAt, wire.size - splitAt)
            // Keep the private socket open. The public response must finish on the HTTP end chunk.
            assertTrue(finished.await(5, TimeUnit.SECONDS))
        }
    }

    private fun checkPublicResponse(port: Int, publicBodyBytes: Int) {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5000
            val input = socket.getInputStream().buffered()
            val out = socket.getOutputStream()
            out.write("GET /stream HTTP/1.1\r\nHost: localhost\r\n\r\n".encodeToByteArray())
            assertEquals("HTTP/1.1 200 OK", readHeaders(input))
            val body = ByteArrayOutputStream()
            while (true) {
                val length = line(input).substringBefore(';').toInt(16)
                if (length == 0) break
                body.write(input.readNBytes(length))
                assertEquals("", line(input))
                if (body.size() == publicBodyBytes) {
                    assertEquals((first + second + terminal).take(publicBodyBytes), body.toString(Charsets.UTF_8))
                    assertEquals(false, writerFinished.get())
                    prefixRead.countDown()
                }
            }
            assertEquals("", line(input))
            assertArrayEquals((first + second + terminal).encodeToByteArray(), body.toByteArray())
            assertTrue(writerFinished.get())
            out.write("GET /next HTTP/1.1\r\nHost: localhost\r\n\r\n".encodeToByteArray())
            assertEquals("HTTP/1.1 200 OK", readHeaders(input))
        }
    }

    private fun readHeaders(input: InputStream): String {
        val start = line(input)
        while (line(input).isNotEmpty()) { }
        return start
    }

    private fun line(input: InputStream): String {
        val bytes = ByteArrayOutputStream()
        var value = input.read()
        while (value != '\r'.code) {
            check(value >= 0) { "HTTP stream ended before CRLF" }
            bytes.write(value)
            value = input.read()
        }
        assertEquals('\n'.code, input.read())
        return bytes.toString(Charsets.US_ASCII)
    }
}
