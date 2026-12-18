package org.zooway.common.observability.reporting

import com.sun.net.httpserver.HttpServer
import ch.qos.logback.core.FileAppender
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ConcurrentHashMap

internal class LogReportFramingTest {
    @Test fun `small segments check each append and production segments throttle length probes`(@TempDir root: Path) {
        val active = root.resolve("billing-0.jsonl")
        Files.write(active,ByteArray(1024))
        fun trigger(bytes: Long) = ReportSizeTrigger().apply {
            maxFileSize = ch.qos.logback.core.util.FileSize(bytes)
            start()
        }
        val small = trigger(1024)
        val event = ch.qos.logback.classic.spi.LoggingEvent()
        assertTrue(small.isTriggeringEvent(active.toFile(),event))
        assertTrue(small.isTriggeringEvent(active.toFile(),event))
        assertEquals(0L,small.checkIncrement.milliseconds)
        assertEquals(100L,trigger(100L*1024*1024).checkIncrement.milliseconds)
    }

    private data class Put(val offset: Long, val bytes: ByteArray)

    @Test @Timeout(30)
    fun `an offline receiver cannot evict sealed segments and only old fully confirmed files are cleaned`(@TempDir root: Path) {
        val dir = Files.createDirectory(root.resolve("pod"))
        val active = dir.resolve("trace.jsonl")
        val rolling = ReportFileRollingPolicy().apply { setParent(FileAppender<Any>().apply { file = active.toString() }) }
        repeat(24) { n ->
            Files.writeString(active, """{"n":$n}""" + "\n")
            rolling.rollover()
        }
        val old = FileTime.from(Instant.now().minus(Duration.ofDays(2)))
        val sealed = filesInDirectory(dir, "pod", setOf("trace"))
        assertEquals(24, sealed.size)
        sealed.forEach { Files.setLastModifiedTime(it.path, old) }
        Files.writeString(active, """{"n":24}""" + "\n")
        rolling.rollover()
        Files.writeString(active, """{"n":25}""" + "\n")
        Files.setLastModifiedTime(active, old)
        val partial = dir.resolve("trace.${UUID.randomUUID()}.jsonl")
        Files.writeString(partial, """{"n":26}""" + "\n" + """{"n":""")
        Files.setLastModifiedTime(partial, old)

        val available = CountDownLatch(1)
        val rejected = CountDownLatch(1)
        val received = ConcurrentHashMap<String, ByteArray>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.use {
                val segment = it.requestURI.path
                it.responseHeaders.set("Upload-Framing", "jsonl")
                val status = when {
                    available.count > 0 -> { rejected.countDown(); 503 }
                    it.requestMethod == "HEAD" -> if (segment in received.keys) 200 else 404
                    else -> { received[segment] = it.requestBody.readAllBytes(); 204 }
                }
                it.responseHeaders.set("Upload-Offset", (received[segment]?.size ?: 0).toString())
                it.sendResponseHeaders(status, -1)
            }
        }
        server.start()
        try {
            val base = URI.create("http://127.0.0.1:${server.address.port}")
            LogReportTransport(base, "gateway", UUID.randomUUID().toString()).use { transport ->
                fun lane() = LogReportStream("gateway", "trace", dir, transport, 25, Duration.ofDays(1))
                val closed = CountDownLatch(0)
                val offline = Thread.ofVirtual().start { lane().run(closed, closed) }
                try {
                    assertTrue(rejected.await(5, java.util.concurrent.TimeUnit.SECONDS))
                } finally {
                    offline.interrupt()
                    offline.join()
                }
                assertTrue(sealed.all { Files.exists(it.path) })
                val stopping = CountDownLatch(1)
                available.countDown()
                val worker = Thread.ofVirtual().start { lane().run(stopping, stopping) }
                try {
                    val until = System.nanoTime() + Duration.ofSeconds(10).toNanos()
                    // The last expired segment can be cleaned before the worker visits the active or partial segment.
                    while ((received.size < 27 || sealed.any { Files.exists(it.path) }) && System.nanoTime() < until) Thread.sleep(25)
                    assertTrue(sealed.none { Files.exists(it.path) })
                    assertEquals(27, received.size)
                    assertEquals(3, filesInDirectory(dir, "pod", setOf("trace")).size) // active, fresh archive, unacknowledged tail
                    assertTrue(Files.exists(partial) && Files.exists(active))
                } finally {
                    stopping.countDown()
                    worker.join()
                }
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    @Timeout(15)
    fun `sender retries the original receipt range and waits for the end of a large line`(@TempDir root: Path) {
        val first = """{"text":"一"}""".toByteArray() + "\r\n".toByteArray()
        val second = """{"n":2}""".toByteArray() + "\n".toByteArray()
        val header = "{\"text\":\"".toByteArray()
        val batchLimit = 1024 * 1024
        // The next PUT will cut through the UTF-8 character, but only after the whole line exists on disk.
        val unfinished = header + ByteArray(batchLimit - header.size - 1) { 'x'.code.toByte() } + "界".toByteArray()
        val file = Files.createDirectory(root.resolve("node-a")).resolve("trace.jsonl")
        Files.write(file, first + second + unfinished)

        val received = CopyOnWriteArrayList<Put>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var confirmed = 0L
        server.createContext("/internal/observability/logs/gateway/node-a/trace/") { exchange ->
            exchange.use {
                it.responseHeaders.set("Upload-Framing", "jsonl")
                val status = if (it.requestMethod == "HEAD") {
                    if (confirmed == 0L) 404 else 200
                } else {
                    val offset = it.requestHeaders.getFirst("Upload-Offset").toLong()
                    val bytes = it.requestBody.readAllBytes()
                    received.add(Put(offset, bytes))
                    if (received.size == 1) {
                        // Another Pod committed the first line after this sender's HEAD.
                        confirmed = first.size.toLong()
                        it.responseHeaders.set("Upload-Verify-Start", "0")
                        it.responseHeaders.set("Upload-Verify-End", confirmed.toString())
                        409
                    } else {
                        confirmed = maxOf(confirmed, offset + bytes.size)
                        204
                    }
                }
                it.responseHeaders.set("Upload-Offset", confirmed.toString())
                it.sendResponseHeaders(status, -1)
            }
        }
        server.start()
        try {
            val base = URI.create("http://127.0.0.1:${server.address.port}")
            LogReportTransport(base, "gateway", UUID.randomUUID().toString()).use { transport ->
                // A finishing reporter drains all sendable bytes, avoiding a timing-based assertion about the partial line.
                val closed = CountDownLatch(0)
                fun drain() = LogReportStream("gateway", "trace", file.parent, transport, 10).run(closed, closed)
                drain()
                assertEquals(3, received.size)
                val completePrefix = first + second
                fun expect(index: Int, offset: Int, bytes: ByteArray) {
                    assertEquals(offset.toLong(), received[index].offset)
                    assertTrue(bytes.contentEquals(received[index].bytes), "PUT $index should contain ${bytes.size} original bytes")
                }
                expect(0, 0, completePrefix)
                expect(1, 0, first)
                expect(2, first.size, second)

                val ending = "\"}\r\n".toByteArray()
                Files.write(file, ending + "{\"unfinished\":".toByteArray(), APPEND)
                drain()
                assertEquals(5, received.size)
                val completeLine = unfinished + ending
                expect(3, completePrefix.size, completeLine.copyOf(batchLimit))
                expect(4, completePrefix.size + batchLimit, completeLine.copyOfRange(batchLimit, completeLine.size))
            }
        } finally {
            server.stop(0)
        }
    }
}
