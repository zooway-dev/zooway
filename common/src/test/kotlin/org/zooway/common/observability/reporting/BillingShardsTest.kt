package org.zooway.common.observability.reporting

import ch.qos.logback.classic.AsyncAppender
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.util.LogbackMDCAdapter
import ch.qos.logback.core.filter.Filter
import ch.qos.logback.core.recovery.ResilientFileOutputStream
import ch.qos.logback.core.rolling.RollingFileAppender
import ch.qos.logback.core.spi.FilterReply
import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpExchange
import org.zooway.common.config.ControlClientSettings
import org.zooway.common.config.LocalDiskSettings
import org.zooway.common.config.LogReportingSettings
import org.zooway.common.config.NodeSettings
import org.zooway.common.files.DirectoryOwner
import org.zooway.common.observability.RuntimeEvent
import java.io.FilterOutputStream
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import tools.jackson.databind.json.JsonMapper
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import org.springframework.boot.convert.ApplicationConversionService
import org.springframework.boot.logging.LoggingInitializationContext
import org.springframework.boot.logging.LoggingSystem
import org.springframework.context.support.GenericApplicationContext
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment

internal class BillingShardsTest {
    private fun event(id: String, kind: String = "attempt_started") = RuntimeEvent("protocol", kind, Instant.EPOCH, id, "attempt")

    @Test fun `lease overrides request and native task observations share their financial owner`() {
        val lease = UUID.randomUUID()
        val hashes = (1..100).map { BillingShards.route(event("r-$it").apply { put("prepaidLeaseId",lease) }) }
        assertEquals(setOf(lease.toString().hashCode()), hashes.toSet())
        assertEquals(BillingShards.route(event("r")), BillingShards.route(event("r","attempt_finished")))
        fun poll(id: String) = event(id, "media_upstream_result").apply {
            put("attemptId",id); put("nativeTaskId","video-42"); put("endpointId","beijing"); put("api","ark-video")
        }
        assertEquals(BillingShards.route(poll("poll-1")), BillingShards.route(poll("poll-2")))
        for (n in 1..16) {
            val stems = (0 until n).flatMap { BillingShards.stemsFor(it,n) }
            assertEquals(BillingShards.stemsFor(0,1), stems.toSet())
            assertEquals(17,stems.size)
        }
    }

    private fun writer(directory: Path, shards: Int,
                       logging: LoggerContext = LoggerFactory.getILoggerFactory() as LoggerContext): BillingFileAppender = BillingFileAppender().also {
        it.context = logging
        it.name = "BILLING_FILE"
        it.directory = directory.toString()
        it.shardCount = shards
        it.start()
    }

    private fun BillingFileAppender.file(path: Path): RollingFileAppender<*> =
        context.statusManager.copyOfStatusList.asSequence().map { it.origin }
            .filterIsInstance<RollingFileAppender<*>>().last { it.file == path.toString() }

    /** Model a native file operation that consumes an interrupt and remains in progress. */
    private fun holdDisk(resume: CountDownLatch, interrupted: CountDownLatch) {
        while (true) {
            try {
                resume.await()
                return
            } catch (_: InterruptedException) {
                interrupted.countDown()
            }
        }
    }

    @Test @Timeout(10)
    fun `LoggerContext stop leaves an in-use file open and a repeated stop remembers the failure`(@TempDir dir: Path) {
        val logging = LoggerContext().apply { mdcAdapter = LogbackMDCAdapter(); start() }
        val appender = writer(dir, 1, logging)
        appender.shutdownTimeout = Duration.ofMillis(150)
        val logger = logging.getLogger("org.zooway.events.billing")
        logger.addAppender(appender)
        logger.info("confirmed")
        val path = dir.resolve("billing-0.jsonl")
        val child = appender.file(path)
        val entered = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val worker = AtomicReference<Thread>()
        child.outputStream = object : FilterOutputStream(Files.newOutputStream(path, APPEND)) {
            override fun write(bytes: ByteArray, off: Int, len: Int) {
                worker.set(Thread.currentThread())
                entered.countDown()
                holdDisk(resume, interrupted)
                out.write(bytes, off, len)
            }
        }
        try {
            requireNotNull(BillingShards.reserve(1)).use { it.submit(0, "in progress") }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val stopping = Thread.ofVirtual().start(logging::stop)
            assertTrue(stopping.join(Duration.ofSeconds(2)))
            assertTrue(interrupted.await(2, TimeUnit.SECONDS))
            assertTrue(worker.get().isDaemon)
            assertTrue(worker.get().isAlive)
            assertTrue(child.isStarted)
            assertEquals(listOf("confirmed"), Files.readAllLines(path))
            assertFalse(appender.stop(Duration.ofSeconds(30)))
            assertNull(LocalBillingSpool.active.get())
            assertTrue(Thread.ofVirtual().start(logging::stop).join(Duration.ofSeconds(2)))
            resume.countDown()
            assertTrue(worker.get().join(Duration.ofSeconds(2)))
            assertFalse(child.isStarted)
            // A lane may already hold the child reference when the writer relinquishes ownership.
            child.rollover()
            assertNull(child.outputStream)
            assertTrue(Files.isRegularFile(path))
            var reclaimed = false
            DirectoryOwner.ifAbandoned(dir) { reclaimed = true }
            assertTrue(reclaimed)
        } finally {
            resume.countDown()
            worker.get()?.join(Duration.ofSeconds(2))
            appender.stop(Duration.ofMillis(100))
            child.stop()
            logging.stop()
        }
    }

    @Test @Timeout(10)
    fun `a stalled child rollover is covered by the same raw Logback stop budget`(@TempDir dir: Path) {
        val logging = LoggerContext().apply { mdcAdapter = LogbackMDCAdapter(); start() }
        val appender = writer(dir, 1, logging)
        appender.shutdownTimeout = Duration.ofMillis(150)
        val logger = logging.getLogger("org.zooway.events.billing")
        logger.addAppender(appender)
        logger.info("confirmed")
        val policy = appender.file(dir.resolve("billing-0.jsonl")).rollingPolicy as ReportFileRollingPolicy
        val entered = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val worker = AtomicReference<Thread>()
        policy.onSeal = {
            worker.set(Thread.currentThread())
            entered.countDown()
            holdDisk(resume, interrupted)
        }
        try {
            val stopping = Thread.ofVirtual().start(logging::stop)
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(stopping.join(Duration.ofSeconds(2)))
            assertTrue(interrupted.await(2, TimeUnit.SECONDS))
            assertTrue(worker.get().isDaemon)
            assertFalse(appender.stop(Duration.ofSeconds(30)))
        } finally {
            resume.countDown()
            worker.get()?.join(Duration.ofSeconds(2))
            logging.stop()
        }
    }

    /** Keep the first PUT on each lane open until all expected senders have arrived. */
    private class Receiver(concurrentPuts: Int) : AutoCloseable {
        val online = CountDownLatch(1)
        val offline = CountDownLatch(concurrentPuts)
        val received = ConcurrentHashMap<String, ByteArray>()
        val streams = ConcurrentHashMap.newKeySet<String>()
        private val puts = CountDownLatch(concurrentPuts)
        private val executor = Executors.newVirtualThreadPerTaskExecutor()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            this.executor = this@Receiver.executor
            createContext("/") { exchange -> exchange.use(::reply) }
            start()
        }
        val uri: URI get() = URI.create("http://127.0.0.1:${server.address.port}")

        private fun reply(exchange: HttpExchange) {
            val segment = exchange.requestURI.path.substringAfterLast('/')
            val status = when {
                online.count > 0 -> {
                    offline.countDown()
                    503
                }
                exchange.requestMethod == "HEAD" -> if (segment in received.keys) 200 else 404
                else -> {
                    val bytes = exchange.requestBody.readAllBytes()
                    streams.add(exchange.requestURI.path.substringBeforeLast('/').substringAfterLast('/'))
                    puts.countDown()
                    check(puts.await(6, TimeUnit.SECONDS))
                    check(received.putIfAbsent(segment, bytes) == null)
                    204
                }
            }
            exchange.responseHeaders.set("Upload-Framing", "jsonl")
            exchange.responseHeaders.set("Upload-Offset", (received[segment]?.size ?: 0).toString())
            exchange.sendResponseHeaders(status, -1)
        }

        override fun close() {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    @Test @Timeout(25)
    fun `billing timeout still flushes every production diagnostic queue and file`(@TempDir root: Path) {
        val output = runReporterProbe(root, "billing")
        assertTrue("billing_spool_stop_timeout occupied=2" in output, output)
    }

    @Test @Timeout(25)
    fun `a diagnostic queue already stopping still requires its child file to finish`(@TempDir root: Path) {
        val output = runReporterProbe(root, "trace")
        assertTrue("log_report_stop_deadline role=gateway" in output, output)
    }

    private fun runReporterProbe(root: Path, blocked: String): String {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val cp = System.getProperty("surefire.test.class.path") ?: System.getProperty("java.class.path")
        val output = root.resolve("output.log")
        Receiver(1).use { receiver ->
            receiver.online.countDown()
            val process = ProcessBuilder(java, "-cp", cp, BillingReporterStopProbe::class.java.name,
                root.toString(), receiver.uri.toString(), blocked).redirectErrorStream(true).redirectOutput(output.toFile()).start()
            try {
                assertTrue(process.waitFor(18, TimeUnit.SECONDS)) { Files.readString(output).takeLast(4000) }
                assertEquals(0, process.exitValue()) { Files.readString(output).takeLast(4000) }
            } finally {
                if (process.isAlive) process.destroyForcibly().waitFor()
            }
            assertEquals(setOf("usage", "trace", "inference"), receiver.streams)
        }
        return Files.readString(output)
    }

    @Test @Timeout(20)
    fun `pull sends every billing lane and usage directly while the collector owns diagnostics`(@TempDir root: Path) {
        val node = Files.createDirectories(root.resolve("gateway/node"))
        val collected = Files.createDirectories(root.resolve("pull/gateway/node"))
        for (i in 0..3) Files.writeString(node.resolve("billing-$i.jsonl"), "billing-$i\n")
        Files.writeString(node.resolve("usage.jsonl"), "usage\n")
        for (stream in listOf("trace", "inference")) {
            Files.writeString(node.resolve("$stream.jsonl"), "old push data\n")
            Files.writeString(collected.resolve("$stream.jsonl"), "collector data\n")
        }
        val env = StandardEnvironment().apply {
            conversionService = ApplicationConversionService()
            propertySources.addFirst(MapPropertySource("test", mapOf("ZOOWAY_LOG_DIR" to root.toString(),
                "zooway.log-report-mode" to "pull", "zooway.log-report-billing-shards" to "4",
                "ZOOWAY_LOG_REPORT_TOKEN" to "r".repeat(32), "ZOOWAY_LOG_REPORT_INTERVAL" to "30ms")))
        }
        val wait = Duration.ofSeconds(1)
        val settings = NodeSettings("gateway", "gateway", "node", "embedded", true, "", wait, 4)
        Receiver(4).use { receiver ->
            receiver.online.countDown()
            val control = ControlClientSettings(receiver.uri, "", wait, wait)
            val reports = LogReportingSettings(env, control, LocalDiskSettings(env))
            GenericApplicationContext().use { context ->
                val reporter = RuntimeLogReporter(context, reports, settings)
                val finished = CountDownLatch(1)
                reporter.start()
                reporter.stop(finished::countDown)
                assertTrue(finished.await(12, TimeUnit.SECONDS))
            }
            assertEquals(setOf("billing", "usage"), receiver.streams)
            val rows = receiver.received.values.map { it.decodeToString().trimEnd() }.sorted()
            assertEquals(listOf("billing-0", "billing-1", "billing-2", "billing-3", "usage"), rows)
        }
    }

    @Test @Timeout(10)
    fun `already encoded receipts keep exact UTF-8 JSONL bytes and ordinary log events still format arguments`(@TempDir dir: Path) {
        val logging = LoggerContext().apply { mdcAdapter = LogbackMDCAdapter(); start() }
        val appender = writer(dir, 1, logging)
        val json = JsonMapper.builder().build().writer()
        val receipt = event("unicode").apply { put("note", "中🙂\n\t\"{}") }
        try {
            val logger = logging.getLogger("org.zooway.events.billing")
            logger.addAppender(appender)
            logger.info("ordinary {}", "中文")
            requireNotNull(BillingShards.reserve(1)).use { BillingShards.write(receipt, json, it) }
            assertTrue(appender.stop(Duration.ofSeconds(3)))
            val segment = filesInDirectory(dir, "unicode", setOf("billing-0")).single()
            val rows = listOf("ordinary 中文", json.writeValueAsString(receipt), "")
            assertArrayEquals(rows.joinToString(System.lineSeparator()).toByteArray(Charsets.UTF_8), Files.readAllBytes(segment.path))
        } finally {
            appender.stop()
            logging.stop()
        }
    }

    @Test @Timeout(10)
    fun `reserved production receipts are encoded and sealed even when the stopping thread is interrupted`(@TempDir root: Path) {
        val directory = root.resolve("billing-node")
        val appender = writer(directory, 1)
        val mapper = JsonMapper.builder().build()
        val json = mapper.writer()
        val expected = listOf("attempt_started", "attempt_finished", "request_outcome")
        try {
            requireNotNull(BillingShards.reserve(expected.size)).use { reservation ->
                for (kind in expected) BillingShards.write(event("req", kind), json, reservation)
            }
            Executors.newVirtualThreadPerTaskExecutor().use { pool ->
                val stopped = pool.submit<Boolean> {
                    Thread.currentThread().interrupt()
                    try {
                        appender.stop()
                        Thread.currentThread().isInterrupted
                    } finally {
                        Thread.interrupted()
                    }
                }
                assertTrue(stopped.get(5, TimeUnit.SECONDS))
            }
            val sealed = filesInDirectory(directory, "billing-node", setOf("billing-0")).single()
            assertTrue(sealed.sealed)
            assertEquals(expected, Files.readAllLines(sealed.path).map { mapper.readTree(it).path("event").asString() })
        } finally {
            appender.stop()
        }
    }

    @Test @Timeout(10)
    fun `a failed file flush keeps the original receipt until the real file recovers`(@TempDir root: Path) {
        val directory = root.resolve("recovery-node")
        val appender = writer(directory, 1)
        val mapper = JsonMapper.builder().build()
        val json = mapper.writer()
        val expected = listOf("attempt_started", "attempt_finished", "request_outcome")
        try {
            // Logback startup statuses identify the actual file appender without a production test hook.
            val child = appender.file(directory.resolve("billing-0.jsonl"))
            val output = child.outputStream as ResilientFileOutputStream
            output.channel.close()
            requireNotNull(BillingShards.reserve(expected.size)).use { reservation ->
                for (kind in expected) BillingShards.write(event("req", kind), json, reservation)
            }
        } finally {
            appender.stop()
        }
        val sealed = filesInDirectory(directory, "recovery-node", setOf("billing-0")).single()
        assertTrue(sealed.sealed)
        assertEquals(expected, Files.readAllLines(sealed.path).map { mapper.readTree(it).path("event").asString() })
    }

    @Test @Timeout(10)
    fun `a partial write is sealed without changing prior bytes and the complete event goes in a new segment`(@TempDir root: Path) {
        val directory = root.resolve("partial-node")
        val active = directory.resolve("billing-0.jsonl")
        val appender = writer(directory, 1)
        val mapper = JsonMapper.builder().build()
        val json = mapper.writer()
        val previous = "{\"confirmed\":true}\n"
        val fragment = "{\"partial\":"
        val expected = listOf("attempt_started", "attempt_finished", "request_outcome")
        try {
            Files.writeString(active, previous, APPEND)
            appender.addFilter(object : Filter<ILoggingEvent>() {
                var injected = false
                override fun decide(event: ILoggingEvent): FilterReply {
                    if (injected) return FilterReply.NEUTRAL
                    injected = true
                    Files.writeString(active, fragment, APPEND)
                    return FilterReply.DENY
                }
            })
            requireNotNull(BillingShards.reserve(expected.size)).use { reservation ->
                for (kind in expected) BillingShards.write(event("req", kind), json, reservation)
            }
        } finally {
            appender.stop()
        }
        val segments = filesInDirectory(directory, "partial-node", setOf("billing-0"))
        assertEquals(2, segments.size)
        assertTrue(segments.all { it.sealed })
        val bytes = segments.map { Files.readString(it.path) }
        assertTrue(previous + fragment in bytes)
        val complete = bytes.single { it != previous + fragment }.lineSequence().filter { it.isNotEmpty() }
        assertEquals(expected, complete.map { mapper.readTree(it).path("event").asString() }.toList())
    }

    @Test @Timeout(25)
    fun `four independent senders recover from outage and flush concurrently on shutdown`(@TempDir root: Path) {
        val dir = root.resolve("node")
        val log = LoggerFactory.getLogger("org.zooway.events.billing") as Logger
        val async = AsyncAppender().apply {
            context = log.loggerContext; discardingThreshold = 0; maxFlushTime = 0
            addAppender(writer(dir,4)); start()
        }
        val additive = log.isAdditive
        log.isAdditive = false
        log.addAppender(async)
        try {
            Executors.newVirtualThreadPerTaskExecutor().use { pool ->
                val calls = (0 until 400).map { i -> pool.submit { BillingShards.write(event("req-$i"), """{"n":$i}""") } }
                calls.forEach { it.get() }
            }
        } finally {
            log.detachAppender(async)
            log.isAdditive = additive
            async.stop()
        }
        val files = filesInDirectory(dir, "node", BillingShards.stemsFor(0,1))
        assertEquals(4, files.size)
        assertTrue(files.all { it.sealed })
        val rows = files.associate { it.stem to Files.readAllLines(it.path) }
        for (i in 0 until 400) assertTrue("""{"n":$i}""" in rows.getValue("billing-${Math.floorMod("req-$i".hashCode(),4)}"))
        val drained = CountDownLatch(1)
        Receiver(4).use { receiver ->
            LogReportTransport(receiver.uri, "gateway", "test").use { transport ->
                val pool = Executors.newVirtualThreadPerTaskExecutor()
                val jobs = (0 until 4).map { lane ->
                    val stream = LogReportStream("gateway", "billing", dir, transport, 20, Duration.ofDays(1), BillingShards.stemsFor(lane, 4))
                    pool.submit { stream.run(drained, drained) }
                }
                try {
                    assertTrue(receiver.offline.await(6, TimeUnit.SECONDS))
                    assertTrue(files.all { Files.exists(it.path) })
                    receiver.online.countDown()
                    drained.countDown()
                    jobs.forEach { it.get(10, TimeUnit.SECONDS) }
                } finally { pool.shutdownNow() }
            }
            assertEquals(4, receiver.received.size)
            for ((segment, bytes) in receiver.received) {
                val expected = rows.getValue("billing-${segment.first().digitToInt(16)}")
                assertEquals(expected, bytes.decodeToString().lines().dropLast(1))
            }
        }
    }

    @Test @Timeout(20)
    fun `one sender drains and reclaims legacy and retired files after downsizing`(@TempDir root: Path) {
        val dir = Files.createDirectory(root.resolve("node"))
        val old = listOf("billing","billing-0","billing-1","billing-2","billing-3","billing-15")
        fun segment(path: Path) = ReportSource(path).use { source -> source.availableBytes(ByteArray(32)); source.segment!! }
        val ids = old.associateWith { stem -> segment(Files.writeString(dir.resolve("$stem.jsonl"),"{}\n")) }
        assertEquals(old.size,ids.values.distinct().size)
        assertEquals("ca3d163bab055381827226140568f3bef7eaac187cebd76878e0b63e9e442356",ids.getValue("billing"))
        writer(dir,1).stop()
        val recovered = filesInDirectory(dir, "node", BillingShards.stemsFor(0,1)).filter { it.sealed }
        assertEquals(ids, recovered.associate { it.stem to segment(it.path) })
        for (file in recovered) Files.setLastModifiedTime(file.path,FileTime.from(Instant.EPOCH))
        val drained = CountDownLatch(1)
        Receiver(1).use { receiver ->
            LogReportTransport(receiver.uri, "gateway", "test").use { transport ->
                val sender = LogReportStream("gateway", "billing", dir, transport, 20, Duration.ofMillis(1), BillingShards.stemsFor(0, 1))
                val thread = Thread.ofVirtual().start { sender.run(drained, drained) }
                try {
                    assertTrue(receiver.offline.await(5, TimeUnit.SECONDS))
                    assertTrue(recovered.all { Files.exists(it.path) })
                    receiver.online.countDown()
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
                    while (recovered.any { Files.exists(it.path) } && System.nanoTime() < deadline) Thread.sleep(20)
                    assertTrue(recovered.none { Files.exists(it.path) })
                    assertEquals(ids.values.toSet(), receiver.received.keys)
                    assertTrue(receiver.received.values.all { it.decodeToString() == "{}\n" })
                    drained.countDown()
                    assertTrue(thread.join(Duration.ofSeconds(2)))
                } finally { thread.interrupt() }
            }
        }
    }
}

/** The production Logback configuration owns the global context, so exercise its real lifecycle in a private JVM. */
internal object BillingReporterStopProbe {
    private val diagnostics = listOf("usage", "trace", "inference")

    @JvmStatic fun main(args: Array<String>) {
        val root = Path.of(args[0])
        val blocked = args[2]
        System.setProperty("ZOOWAY_LOG_DIR", root.toString())
        System.setProperty("ZOOWAY_INSTANCE_ID", "shutdown-test")
        val env = StandardEnvironment().apply {
            conversionService = ApplicationConversionService()
            propertySources.addFirst(MapPropertySource("test", mapOf("zooway.log-service" to "gateway",
                "zooway.log-report-billing-shards" to "1", "ZOOWAY_LOG_MIN_FREE_BYTES" to "0B",
                "ZOOWAY_LOG_REPORT_TOKEN" to "t".repeat(32), "ZOOWAY_LOG_REPORT_INTERVAL" to "20ms",
                "ZOOWAY_LOG_REPORT_SHUTDOWN_TIMEOUT" to "2s")))
        }
        val system = LoggingSystem.get(javaClass.classLoader)
        system.beforeInitialize()
        system.initialize(LoggingInitializationContext(env), "classpath:org/zooway/common/observability/runtime-logback.xml", null)
        val logging = LoggerFactory.getILoggerFactory() as LoggerContext
        val billing = logging.getLogger("org.zooway.events.billing").getAppender("BILLING_FILE") as BillingFileAppender
        val wait = Duration.ofSeconds(1)
        val control = ControlClientSettings(URI.create(args[1]), "", wait, wait)
        val settings = LogReportingSettings(env, control, LocalDiskSettings(env))
        val node = NodeSettings("gateway", "gateway", "shutdown-test", "embedded", true, "", wait, 1)
        try {
            GenericApplicationContext().use { context ->
                val reporter = RuntimeLogReporter(context, settings, node)
                reporter.start()
                for (stream in diagnostics) logging.getLogger("org.zooway.events.$stream").info("$stream-row")
                if (blocked == "billing") blockBilling(billing, reporter) else blockTrace(logging, reporter)
            }
        } finally {
            logging.stop()
        }
    }

    private fun blockBilling(billing: BillingFileAppender, reporter: RuntimeLogReporter) {
        val retry = CountDownLatch(2)
        billing.addFilter(object : Filter<ILoggingEvent>() {
            override fun decide(event: ILoggingEvent): FilterReply {
                retry.countDown()
                return FilterReply.DENY
            }
        })
        requireNotNull(BillingShards.reserve(2)).use {
            it.submit(0, "in progress")
            it.submit(0, "queued")
        }
        check(retry.await(3, TimeUnit.SECONDS))
        val done = CountDownLatch(1)
        reporter.stop(done::countDown)
        val directory = Path.of(billing.directory)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (true) {
            val files = filesInDirectory(directory, "shutdown-test", diagnostics.toSet()).filter { it.sealed }
            if (files.size == diagnostics.size) {
                for (file in files) check(Files.readAllLines(file.path) == listOf("${file.stem}-row"))
                break
            }
            check(System.nanoTime() < deadline) { "Missing diagnostic archives: $files" }
            Thread.sleep(10)
        }
        // The diagnostics reached disk while the only billing writer was still retrying.
        check(LocalBillingSpool.active.get() != null)
        check(done.await(5, TimeUnit.SECONDS))
        check(!billing.stop(Duration.ofSeconds(30)))
    }

    private fun blockTrace(logging: LoggerContext, reporter: RuntimeLogReporter) {
        val trace = logging.getLogger("org.zooway.events.trace").getAppender("TRACE") as AsyncAppender
        val file = trace.getAppender("TRACE_FILE") as RollingFileAppender<*>
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        (file.rollingPolicy as ReportFileRollingPolicy).onSeal = {
            entered.countDown()
            while (resume.count != 0L) {
                try {
                    resume.await()
                } catch (_: InterruptedException) {
                    // Simulate a filesystem that cannot abort its close.
                }
            }
        }
        val peer = Thread.ofVirtual().start(trace::stop)
        try {
            check(entered.await(3, TimeUnit.SECONDS))
            check(!trace.isStarted)
            val done = CountDownLatch(1)
            reporter.stop(done::countDown)
            check(done.await(5, TimeUnit.SECONDS))
            check(trace.iteratorForAppenders().hasNext()) { "Trace file closed before disk resumed" }
        } finally {
            resume.countDown()
            check(peer.join(Duration.ofSeconds(3)))
            file.rollover()
            check(file.outputStream == null) { "Late maintenance reopened a sealed diagnostic file" }
        }
    }
}
