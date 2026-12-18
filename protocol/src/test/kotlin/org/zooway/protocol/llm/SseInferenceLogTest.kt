package org.zooway.protocol.llm

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import org.zooway.common.observability.AttemptRef
import org.zooway.common.observability.reporting.capture.InferenceLog
import org.zooway.protocol.llm.sse.SseEventReader
import org.zooway.protocol.llm.sse.SseEventResult
import org.zooway.protocol.llm.sse.SseInferenceLog
import org.zooway.protocol.transport.InvalidUpstreamResponse
import java.util.Base64
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

internal class SseInferenceLogTest {
    @Test fun `errors only records a fragmented bad event and discards adjacent good events`() {
        recording(errorsOnly = true) { log, rows ->
            val reader = SseEventReader(2048, true, { true }, log, { _, data, _, _ ->
                if (data == "broken") throw InvalidUpstreamResponse()
                SseEventResult()
            })
            reader.accept("data: good\n\ndata: bro".toByteArray()) {}
            assertTrue(rows.isEmpty())
            assertThrows(InvalidUpstreamResponse::class.java) { reader.accept("ken\n\ndata: later\n\n".toByteArray()) {} }
            val proof = rows.remove()
            assertEquals("sse_chunk", proof.path("event").asString())
            assertEquals(2, proof.path("eventIndex").asInt())
            assertEquals("data: broken\n\n", Base64.getDecoder().decode(proof.path("body").asString()).decodeToString())
            assertTrue(rows.isEmpty())
        }
    }

    @Test fun `oversized first read records only the bounded frame prefix`() {
        recording(errorsOnly = true) { log, rows ->
            val reader = SseEventReader(16, true, { true }, log, { _, _, _, _ -> SseEventResult() })
            assertThrows(InvalidUpstreamResponse::class.java) { reader.accept(ByteArray(3000) { 65 }) {} }
            val proof = rows.remove()
            assertFalse(proof.path("complete").asBoolean())
            assertArrayEquals(ByteArray(16) { 65 }, Base64.getDecoder().decode(proof.path("body").asString()))
            assertTrue(rows.isEmpty())
        }
    }
    @Test fun `a continuation carries 256 Unicode scalars across both the size limit and separate response buffers`() {
        recording { log, rows ->
            val left = "𠀀".repeat(255).toByteArray()
            val final = "终".toByteArray()
            val n = 192 * 1024
            val head = ByteArray(n - left.size - 2) { 32 } + left + final.copyOfRange(0, 2)
            log.write(1, 0, head + final.last(), 0, head.size + 1, true)
            assertFalse(rows.remove().has("searchPrefix"))
            val cut = rows.remove()
            val decode = Base64.getDecoder()
            val suffix = decode.decode(cut.path("searchPrefix").asString())
            assertTrue(suffix.size <= InferenceLog.SearchTail.MAX_BYTES)
            assertTrue((suffix + decode.decode(cut.path("body").asString())).toString(Charsets.UTF_8).endsWith("𠀀".repeat(255) + "终"))
            log.write(2, 0, final, 0, 1, false)
            log.write(2, 1, final, 1, 2, false)
            log.write(2, 2, final, 2, 3, true)
            assertFalse(rows.remove().has("searchPrefix"))
            assertArrayEquals(final.copyOf(1), decode.decode(rows.remove().path("searchPrefix").asString()))
            assertArrayEquals(final.copyOf(2), decode.decode(rows.remove().path("searchPrefix").asString()))
        }
    }

    @Test fun `first frame is immediate and a quiet stream flushes without a following read`() {
        recording { log, rows ->
            for (index in 1L..3L) log.write(index, 0, byteArrayOf(65), 0, 1, true, "文")
            val first = rows.remove()
            assertEquals("sse_chunk", first.path("event").asString())
            assertTrue(first.path("standalone").asBoolean())
            assertNull(rows.poll())
            val block = requireNotNull(rows.poll(5, TimeUnit.SECONDS))
            assertEquals(listOf(2L, 3L), block.path("frames").toList().map { it.path("eventIndex").longValue() })
            assertEquals(block.path("timestamp"), block.path("frames")[0].path("timestamp"))
            assertEquals("5paH", block.path("frames")[0].path("output").asString())
            log.write(4, 0, byteArrayOf(66), 0, 1, true)
            log.drain()
            assertEquals(4L, rows.remove().path("frames")[0].path("eventIndex").longValue())
            log.write(5, 0, byteArrayOf(67), 0, 1, true)
            log.drain()
            assertEquals("sse_chunk", rows.remove().path("event").asString())
            assertTrue(rows.isEmpty())
        }
    }

    @Test fun `count and byte limits seal blocks and multipart or oversized frames retain piece IDs`() {
        recording { log, rows ->
            for (i in 1L..65L) log.write(i, 0, byteArrayOf(0), 0, 1, true)
            assertEquals(1L, rows.remove().path("eventIndex").longValue())
            assertEquals(64, rows.remove().path("frames").size())
            val large = ByteArray(InferenceLog.SSE_BLOCK_BYTES + 1)
            log.write(66, 0, large, 0, 16384, true)
            log.write(67, 0, large, 0, 16384, true)
            assertEquals(2, rows.remove().path("frames").size())
            log.write(68, 0, large, 0, large.size, true)
            assertEquals("sse_chunk", rows.remove().path("event").asString())
            log.write(69, 0, large, 0, 1, true)
            val next = log.write(70, 0, large, 0, 1, false)
            log.write(70, next, large, 1, 2, true)
            assertEquals(69L, rows.remove().path("frames")[0].path("eventIndex").longValue())
            assertFalse(rows.remove().path("complete").asBoolean())
            assertEquals(1L, rows.remove().path("piece").longValue())
        }
    }

    private fun recording(errorsOnly: Boolean = false, test: (SseInferenceLog, LinkedBlockingQueue<JsonNode>) -> Unit) {
        val id = UUID.randomUUID().toString()
        val logger = LoggerFactory.getLogger("org.zooway.events.inference") as Logger
        val rows = LinkedBlockingQueue<JsonNode>()
        val sink = object : AppenderBase<ILoggingEvent>() {
            override fun append(event: ILoggingEvent) {
                val row = JsonMapper.shared().readTree(event.formattedMessage)
                if (row.path("requestId").asString() == id) rows.add(row)
            }
        }
        val additive = logger.isAdditive
        val level = logger.level
        logger.isAdditive = false
        logger.level = Level.INFO
        sink.start()
        logger.addAppender(sink)
        val log = SseInferenceLog(AttemptRef(id, "a"), rawFrames = !errorsOnly, captureFault = { errorsOnly })
        try { test(log, rows) } finally {
            log.drain()
            logger.detachAppender(sink)
            logger.isAdditive = additive
            logger.level = level
            sink.stop()
        }
    }
}
