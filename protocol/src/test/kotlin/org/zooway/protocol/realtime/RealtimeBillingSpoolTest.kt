package org.zooway.protocol.realtime

import ch.qos.logback.classic.LoggerContext
import org.zooway.common.billing.BillingMode
import org.zooway.common.delegation.REALTIME_API
import org.zooway.common.delegation.RealtimeCall
import org.zooway.common.observability.AttemptRef
import org.zooway.common.observability.reporting.BillingFileAppender
import org.zooway.common.observability.reporting.BillingShards
import org.zooway.protocol.TestProviders
import org.zooway.protocol.catalog.UpstreamAuth
import org.zooway.protocol.catalog.UpstreamEndpoint
import org.zooway.protocol.transport.OutboundHeaders
import org.zooway.protocol.transport.UpstreamProxy
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import org.springframework.core.io.buffer.DefaultDataBufferFactory
import org.springframework.web.reactive.socket.WebSocketMessage
import tools.jackson.databind.json.JsonMapper

class RealtimeBillingSpoolTest {
    private val mapper = JsonMapper.shared()
    private val buffers = DefaultDataBufferFactory.sharedInstance
    private fun text(value: String) = WebSocketMessage(WebSocketMessage.Type.TEXT, buffers.wrap(value.toByteArray()))
    private val endpoint = UpstreamEndpoint("test", "bailian-beijing", "voice", null, URI("https://example.org"), "",
        OutboundHeaders.compile("test", emptyMap(), emptyMap()), UpstreamProxy(), UpstreamAuth.BEARER, null)

    @Test @Timeout(20)
    fun `cancelled vendor read still precedes the final sweep of active responses`(@TempDir dir: Path) {
        val files = BillingFileAppender().apply {
            context = LoggerFactory.getILoggerFactory() as LoggerContext
            directory = dir.toString()
            shardCount = 1
            spoolCapacity = 3
            start()
        }
        val blocker = checkNotNull(BillingShards.reserveStream())
        val stream = checkNotNull(BillingShards.reserveStream())
        val reached = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val events = TestProviders.realtime.single { it.api == REALTIME_API }.events(mapper, RealtimeCall(AttemptRef("r", "a"), "voice", Long.MAX_VALUE),
            endpoint, captureErrors = false, accounting = BillingMode.current, stream = stream)
        fun vendor(type: String, id: String): reactor.core.publisher.Mono<WebSocketMessage> {
            val payload = """{"type":"$type","response":{"id":"$id","status":"completed","usage":{"input_tokens":4,"output_tokens":1}}}"""
            val frame = text(payload)
            return try { events.localVendorFrame(frame, ::text) } finally { frame.release() }
        }
        fun delivered(type: String, id: String) = checkNotNull(vendor(type, id).block(Duration.ofSeconds(2))).release()

        try {
            delivered("response.created", "paid")
            delivered("response.done", "paid")
            delivered("response.done", "paid")
            delivered("response.created", "open")
            blocker.submit { reached.countDown(); check(resume.await(8, TimeUnit.SECONDS)) }
            assertTrue(reached.await(2, TimeUnit.SECONDS))
            val queued = vendor("response.created", "disconnecting").toFuture()
            assertFalse(queued.isDone)
            assertTrue(queued.cancel(false))
            events.end("disconnected")
        } finally {
            resume.countDown()
            blocker.finish {}
            events.end("shutdown")
            files.stop()
        }

        val segments = Files.newDirectoryStream(dir, "billing-0.*.jsonl").use { it.toList() }
        assertEquals(1, segments.size)
        val records = Files.readAllLines(segments.single()).map(mapper::readTree)
        assertEquals(3, records.size)
        val byId = records.associateBy { it.path("upstreamResponseId").asString("") }
        assertEquals(setOf("paid", "open", "disconnecting"), byId.keys)
        assertEquals(true, byId.getValue("paid").path("usageFinal").booleanValue())
        for (id in listOf("open", "disconnecting")) {
            assertEquals(false, byId.getValue(id).path("usageFinal").booleanValue())
            assertEquals("disconnected", byId.getValue(id).path("reason").asString(""))
        }
    }
}
