package org.zooway.common.observability.reporting

import ch.qos.logback.classic.LoggerContext
import com.sun.net.httpserver.HttpServer
import org.zooway.common.config.ControlClientSettings
import org.zooway.common.config.LocalDiskSettings
import org.zooway.common.config.LogReportingSettings
import org.zooway.common.config.NodeSettings
import org.zooway.common.files.DirectoryOwner
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.security.Permission
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledForJreRange
import org.junit.jupiter.api.condition.JRE
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import org.springframework.boot.convert.ApplicationConversionService
import org.springframework.boot.logging.LoggingInitializationContext
import org.springframework.boot.logging.LoggingSystem
import org.springframework.context.support.GenericApplicationContext
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment

internal class InstanceLogIsolationTest {
    @Test @EnabledForJreRange(min = JRE.JAVA_21, max = JRE.JAVA_23)
    fun `push and pull workers never open the live sibling during upload rotation or eviction`(@TempDir root: Path) {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val cp = System.getProperty("surefire.test.class.path") ?: System.getProperty("java.class.path")
        for (mode in listOf("push", "pull")) {
            val output = root.resolve("$mode.log")
            val builder = ProcessBuilder(java, "-Djava.security.manager=allow", "-cp", cp,
                InstanceLogProbe::class.java.name, root.resolve(mode).toString(), mode)
            builder.environment().remove("ZOOWAY_INSTANCE_ID")
            val process = builder.redirectErrorStream(true).redirectOutput(output.toFile()).start()
            try {
                assertTrue(process.waitFor(30, TimeUnit.SECONDS)) { Files.readString(output).takeLast(4000) }
                assertEquals(0, process.exitValue()) { Files.readString(output).takeLast(4000) }
            } finally { if (process.isAlive) process.destroyForcibly().waitFor() }
        }
    }
}

/** Intercept JDK 21 filesystem checks in a dedicated JVM, including directory opens and attribute reads. */
@Suppress("DEPRECATION")
object InstanceLogProbe {
    private val streams = listOf("billing", "trace", "inference", "usage")

    @JvmStatic fun main(args: Array<String>) {
        val root = Path.of(args[0])
        val mode = args[1]
        val role = if (mode == "push") "gateway" else "protocol"
        System.setProperty("ZOOWAY_LOG_DIR", root.toString())
        System.setProperty("ZOOWAY_LOG_MAX_FILE_SIZE", "1KB")
        System.setProperty("PID", ProcessHandle.current().pid().toString())
        if (mode == "pull") System.setProperty("ZOOWAY_INSTANCE_ID", "explicit-id")
        val env = StandardEnvironment().apply {
            conversionService = ApplicationConversionService()
            propertySources.addFirst(MapPropertySource("test", mapOf("zooway.log-service" to role,
                "zooway.log-report-mode" to mode, "zooway.log-report-billing-shards" to "1",
                "ZOOWAY_LOG_REPORT_TOKEN" to "t".repeat(32), "ZOOWAY_LOG_REPORT_INTERVAL" to "25ms",
                "ZOOWAY_DIAGNOSTIC_MAX_BYTES" to "1MB", "ZOOWAY_LOG_MIN_FREE_BYTES" to "0B")))
        }
        val logging = LoggingSystem.get(javaClass.classLoader)
        logging.beforeInitialize()
        logging.initialize(LoggingInitializationContext(env), "classpath:org/zooway/common/observability/runtime-logback.xml", null)
        val logger = LoggerFactory.getILoggerFactory() as LoggerContext
        val appender = logger.getLogger("org.zooway.events.billing").getAppender("BILLING_FILE") as BillingFileAppender
        val push = Path.of(appender.directory)
        val instance = push.fileName.toString()
        if (mode == "push") check(instance.endsWith("-" + ProcessHandle.current().pid())) else check(instance == "explicit-id")
        val pull = root.resolve("pull").resolve(role).resolve(instance)
        val diagnostic = if (mode == "pull") pull else push
        val capacity = diagnostic.resolve("inference.${UUID.randomUUID()}.jsonl")
        Files.write(capacity, ByteArray(1100 * 1024))
        Files.setLastModifiedTime(capacity, FileTime.fromMillis(1000))
        val previousMode = if (mode == "pull") push else pull
        val expired = Files.createDirectories(previousMode).resolve("trace.${UUID.randomUUID()}.jsonl")
        Files.writeString(expired, "old trace\n")
        Files.setLastModifiedTime(expired, FileTime.fromMillis(2000))
        val received = ConcurrentHashMap.newKeySet<String>()
        val offsets = ConcurrentHashMap<String, Long>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/internal/observability/logs/$role/$instance/") { exchange ->
            exchange.use {
                val bytes = it.requestBody.readAllBytes()
                val put = it.requestMethod == "PUT"
                val path = it.requestURI.path
                if (put) {
                    received.add(path.substringBeforeLast('/').substringAfterLast('/'))
                    offsets[path] = it.requestHeaders.getFirst("Upload-Offset").toLong() + bytes.size
                }
                it.responseHeaders.set("Upload-Offset", (offsets[path] ?: 0).toString())
                it.sendResponseHeaders(if (put) 204 else if (path in offsets.keys) 200 else 404, -1)
            }
        }
        server.start()
        try {
            val control = ControlClientSettings(URI.create("http://127.0.0.1:${server.address.port}"), "", Duration.ofSeconds(1), Duration.ofSeconds(1))
            val settings = LogReportingSettings(env, control, LocalDiskSettings(env))
            val node = NodeSettings(role, role, "", "embedded", false, "", Duration.ofSeconds(1), 1)
            val expected = if (mode == "pull") setOf("billing", "usage") else streams.toSet()
            val neighbors = listOf(push.resolveSibling("sibling"), pull.resolveSibling("sibling"))
            withSiblingWriter(neighbors, mode) {
                GenericApplicationContext().use { context ->
                    val reporter = RuntimeLogReporter(context, settings, node)
                    audit(neighbors, push) { exercise(reporter, push, capacity, expired, expected, received) }
                }
            }
        } finally { server.stop(0); logger.stop() }
    }

    private fun exercise(reporter: RuntimeLogReporter, push: Path, capacity: Path, expired: Path, expected: Set<String>, received: Set<String>) {
        reporter.start()
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
            var sequence = 0
            do {
                // The first record identifies a segment across rollovers, just as production request IDs do.
                for (stream in streams) LoggerFactory.getLogger("org.zooway.events.$stream").info("fixture {} {}", sequence++, "x".repeat(600))
                Thread.sleep(30)
                val rolled = Files.newDirectoryStream(push, "billing-0.*.jsonl").use { it.iterator().hasNext() }
                if (rolled && received == expected && Files.notExists(capacity) && Files.notExists(expired)) return
            } while (System.nanoTime() < deadline)
            error("Expected $expected, received $received, quota file exists=${Files.exists(capacity)}, expired file exists=${Files.exists(expired)}")
        } finally {
            val stopped = CountDownLatch(1)
            reporter.stop(stopped::countDown)
            check(stopped.await(8, TimeUnit.SECONDS)) { "Report lanes did not drain" }
        }
    }

    private fun withSiblingWriter(dirs: List<Path>, mode: String, run: () -> Unit) {
        val owners = dirs.map(DirectoryOwner::open)
        val outputs = streams.map { stream ->
            val dir = if (mode == "pull" && stream in setOf("trace", "inference")) dirs.last() else dirs.first()
            Files.newOutputStream(dir.resolve(if (stream == "billing") "billing-0.jsonl" else "$stream.jsonl"))
        }
        val writes = AtomicInteger()
        val writer = Thread.ofVirtual().start {
            try {
                while (true) {
                    outputs.forEach { it.write("sibling\n".toByteArray()) }
                    writes.incrementAndGet()
                    Thread.sleep(5)
                }
            } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        }
        try { run(); check(writes.get() > 1) } finally {
            writer.interrupt()
            writer.join()
            outputs.forEach { it.close() }
            owners.forEach { it.close() }
        }
    }

    private fun audit(dirs: List<Path>, own: Path, run: () -> Unit) {
        val forbidden = dirs.map(Path::toString)
        val opened = ConcurrentHashMap.newKeySet<String>()
        val expected = setOf(own.resolve("billing-0.jsonl").toString(), own.resolve("usage.jsonl").toString())
        val observed = ConcurrentHashMap.newKeySet<String>()
        val observer = object : SecurityManager() {
            // Observe filesystem accesses only. HttpClient checks its loopback URI with the two-argument overload.
            override fun checkPermission(permission: Permission) {}
            override fun checkPermission(permission: Permission, context: Any?) {}
            private fun record(file: String) {
                if (forbidden.any { file == it || file.startsWith(it + java.io.File.separator) })
                    opened.add(Thread.currentThread().name + " " + file)
            }
            override fun checkRead(file: String) {
                record(file)
                if (file in expected && Thread.currentThread().name.startsWith("log-report-")) observed.add(file)
            }
            override fun checkWrite(file: String) = record(file)
            override fun checkDelete(file: String) = record(file)
        }
        System.setSecurityManager(observer)
        try {
            Files.newDirectoryStream(dirs.first()).close()
            check(opened.isNotEmpty()) { "Probe missed its calibration directory open" }
            opened.clear()
            run()
        } finally { System.setSecurityManager(null) }
        check(opened.isEmpty()) { "Access to the live sibling: $opened" }
        check(observed == expected) { "Expected sender reads of $expected, recorded $observed" }
    }
}
