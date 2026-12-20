package org.zooway.gateway.observability

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import org.zooway.gateway.api.paths.TraceEndpoints
import org.zooway.common.config.NodeSettings
import org.zooway.common.lifecycle.InFlightCalls
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.http.server.PathContainer
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter
import reactor.netty.http.server.HttpServer
import tools.jackson.databind.json.JsonMapper

internal class RequestHttpTraceTest {
    @Test fun `both trace events expose the HTTP operation but not the query or path parameters`() {
        val mapper = JsonMapper.builder().build()
        val calls = InFlightCalls(NodeSettings("gateway", "gateway", "g1", "remote", false, "", Duration.ofSeconds(15), 4))
        val lifecycle = GatewayRequestLifecycle(null, mapper, calls)
        val handler = lifecycle.apply { _, response -> response.setComplete() }
        val lines = LinkedBlockingQueue<String>()
        val listener = object : AppenderBase<ILoggingEvent>() {
            override fun append(event: ILoggingEvent) { lines.offer(event.formattedMessage) }
        }
        val logger = LoggerFactory.getLogger("org.zooway.events.trace") as Logger
        val server = HttpServer.create().host("127.0.0.1").port(0).handle(ReactorHttpHandlerAdapter(handler)).bindNow()
        listener.start()
        logger.addAppender(listener)
        try {
            val uri = URI.create("http://127.0.0.1:${server.port()}/gateway/v1/files/private-id?key=private-query")
            val request = HttpRequest.newBuilder(uri).DELETE().timeout(Duration.ofSeconds(5)).build()
            val reply = HttpClient.newHttpClient().use { it.send(request, HttpResponse.BodyHandlers.discarding()) }
            assertEquals(200, reply.statusCode())
            for (name in listOf("gateway_request_started", "gateway_request_finished")) {
                val line = requireNotNull(lines.poll(5, TimeUnit.SECONDS))
                val event = mapper.readTree(line)
                assertEquals(name, event.path("event").asString())
                assertEquals("files", event.path("api").asString())
                assertEquals("DELETE", event.path("httpMethod").asString())
                assertEquals("/v1/files/{id}", event.path("requestPath").asString())
                assertFalse("private-" in line)
            }
        } finally {
            logger.detachAppender(listener)
            listener.stop()
            server.disposeNow()
        }
    }

    @Test fun `trace suffixes are bounded route templates even on malformed and oversized requests`() {
        fun suffix(path: String) = TraceEndpoints.path(PathContainer.parsePath("/gateway$path"))
        assertEquals("/v1/files", suffix("/v1/files"))
        assertEquals("/v1/files/{id}/content", suffix("/v1/files/" + "x".repeat(4096) + "/content"))
        assertEquals("/v1/batches/{id}/cancel", suffix("/v1/batches/b1/cancel"))
        assertEquals("/v1/media/batches/{id}/items/{item}", suffix("/v1/media/batches/b2/items/extra"))
        assertEquals("/api/v1/tasks/{id}", suffix("/api/v1/tasks/t1"))
        assertEquals("/v1beta/models/{model}:generateContent", suffix("/v1beta/models/hidden:generateContent"))
        assertEquals("/v1/chat/completions", suffix("/v1/chat/completions"))
        assertNull(suffix("/v1/files/bad/secret"))
        assertNull(suffix("/unknown/secret"))
    }
}
