package org.zooway.common.observability.reporting

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.LoggingEvent
import ch.qos.logback.core.AppenderBase
import org.zooway.common.config.ControlClientSettings
import org.zooway.common.config.LocalDiskSettings
import org.zooway.common.config.LogReportingSettings
import org.zooway.common.files.DirectoryOwner
import org.zooway.common.files.UploadWorkFiles
import java.net.URI
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.convert.ApplicationConversionService
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment

internal class DiagnosticSpoolTest {
    private fun settings(root: Path, free: String = "0B"): LogReportingSettings {
        val env = StandardEnvironment()
        env.conversionService = ApplicationConversionService()
        env.propertySources.addFirst(MapPropertySource("test", mapOf("ZOOWAY_LOG_DIR" to root.toString(),
            "ZOOWAY_LOG_REPORT_TOKEN" to "r".repeat(32), "ZOOWAY_DIAGNOSTIC_MAX_BYTES" to "1MB",
            "ZOOWAY_LOG_MIN_FREE_BYTES" to free, "ZOOWAY_ORPHAN_RETENTION" to "1s")))
        val control = ControlClientSettings(URI("http://127.0.0.1:1"),"",Duration.ofSeconds(1),Duration.ofSeconds(1))
        return LogReportingSettings(env,control,LocalDiskSettings(env))
    }

    private fun retention(root: Path, free: String = "0B") =
        DiagnosticLogRetention(settings(root, free), "gateway", root.resolve("gateway/one"), root.resolve("pull/gateway/one"))

    @Test fun `oldest combined push and pull diagnostics go first while active files and finance survive`(@TempDir root: Path) {
        val a = Files.createDirectories(root.resolve("gateway/one"))
        val b = Files.createDirectories(root.resolve("pull/gateway/one"))
        val now = Instant.now()
        fun file(dir: Path, stream: String, name: String, age: Long): Path {
            val path = Files.write(dir.resolve("$stream$name.jsonl"), ByteArray(320 * 1024))
            Files.setLastModifiedTime(path, FileTime.from(now.minusSeconds(age)))
            return path
        }
        val old = file(a,"inference",".${UUID.randomUUID()}",50)
        val next = file(b,"trace",".${UUID.randomUUID()}",40)
        val recent = file(a,"trace",".${UUID.randomUUID()}",10)
        val growing = file(b,"inference","",100)
        val billing = file(a,"billing",".${UUID.randomUUID()}",200)
        val cleanup = retention(root)
        cleanup.capacity()
        assertFalse(Files.exists(old))
        assertTrue(listOf(next,recent,growing,billing).all { Files.exists(it) })
        val queue = DiagnosticAsyncAppender()
        retention(root, "1000000GB").apply { appenders = listOf(queue) }.capacity()
        assertTrue(queue.lowDisk)
        assertFalse(Files.exists(next) || Files.exists(recent))
        assertTrue(Files.exists(growing) && Files.exists(billing))
        cleanup.appenders = listOf(queue)
        cleanup.capacity()
        assertFalse(queue.lowDisk)
    }

    @Test @Timeout(20) fun `a stalled diagnostic writer cannot wait on the caller`() {
        val context = LoggerContext()
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val file = object : AppenderBase<ILoggingEvent>() {
            override fun append(event: ILoggingEvent) {
                entered.countDown()
                resume.await(15, TimeUnit.SECONDS)
            }
        }.apply { this.context = context; start() }
        val async = DiagnosticAsyncAppender().apply {
            this.context = context
            queueSize = 2
            discardingThreshold = 1
            setNeverBlock(true)
            addAppender(file)
            start()
        }
        try {
            val logger = context.getLogger("diagnostic")
            fun event() = LoggingEvent("fixture",logger,Level.INFO,"frame",null,null).also { it.setMDCPropertyMap(emptyMap()) }
            async.doAppend(event())
            assertTrue(entered.await(3,TimeUnit.SECONDS))
            val returned = CountDownLatch(1)
            Thread.ofVirtual().start { repeat(100) { async.doAppend(event()) }; returned.countDown() }
            assertTrue(returned.await(3,TimeUnit.SECONDS))
            assertTrue(async.discardedSinceSweep() >= 98)
        } finally {
            resume.countDown()
            async.stop()
            context.stop()
        }
    }

    @Test fun `capacity releases held descriptors on Unix and preserves other names and finance`(@TempDir root: Path) {
        val role = Files.createDirectories(root.resolve("gateway"))
        val dir = Files.createDirectory(role.resolve("one"))
        val bytes = ByteArray(1024 * 1024) { 53 }
        val source = Files.write(dir.resolve("trace.${UUID.randomUUID()}.jsonl"), bytes)
        val unix = "unix" in source.fileSystem.supportedFileAttributeViews()
        val file = filesInDirectory(dir, "one", setOf("trace")).single()
        FileChannel.open(source, READ).use { held ->
            assertTrue(DiagnosticEviction.remove(file))
            assertEquals(if (unix) 0L else bytes.size.toLong(), held.size())
        }
        assertFalse(Files.exists(source))
        val billing = Files.write(dir.resolve("billing.${UUID.randomUUID()}.jsonl"), bytes)
        val linked = Files.createLink(dir.resolve("inference.${UUID.randomUUID()}.jsonl"), billing)
        assertTrue(DiagnosticEviction.remove(filesInDirectory(dir, "one", setOf("inference")).single()))
        assertFalse(Files.exists(linked))
        assertFalse(DiagnosticEviction.remove(filesInDirectory(dir, "one", setOf("billing")).single()))
        assertArrayEquals(bytes, Files.readAllBytes(billing))
        val changed = Files.write(source, byteArrayOf(1))
        val stale = filesInDirectory(dir, "one", setOf("trace")).single()
        Files.move(changed, dir.resolve("renamed"))
        Files.createLink(changed, billing)
        assertFalse(DiagnosticEviction.remove(stale))
        assertArrayEquals(bytes, Files.readAllBytes(changed))
    }

    @Test fun `capacity and recovery skip symlinks at either level of the pull volume`(@TempDir root: Path) {
        org.junit.jupiter.api.Assumptions.assumeTrue("unix" in root.fileSystem.supportedFileAttributeViews())
        val external = Files.createDirectory(root.resolve("external"))
        val dir = external.resolve("gateway/one")
        DirectoryOwner.open(dir).close()
        val segment = Files.write(dir.resolve("trace.${UUID.randomUUID()}.jsonl"), ByteArray(2 * 1024 * 1024))
        Files.setLastModifiedTime(segment, FileTime.fromMillis(1000))
        for (level in listOf("pull", "role")) {
            val spool = root.resolve(level + "-spool")
            val push = Files.createDirectories(spool.resolve("gateway/one"))
            val pull = spool.resolve("pull")
            if (level == "pull") Files.createSymbolicLink(pull, external)
            else Files.createSymbolicLink(Files.createDirectory(pull).resolve("gateway"), dir.parent)
            retention(spool).capacity()
            val settings = settings(spool)
            LogReportTransport(settings.endpoint, "gateway", settings.token).use { transport ->
                LogReportRecovery("gateway", settings, transport).scan(push, pull.resolve("gateway/one"), emptyMap())
            }
            assertEquals(2L * 1024 * 1024, Files.size(segment), level)
        }
    }

    @Test fun `Unix recovers interrupted eviction even below budget`(@TempDir root: Path) {
        org.junit.jupiter.api.Assumptions.assumeTrue("unix" in root.fileSystem.supportedFileAttributeViews())
        val role = Files.createDirectories(root.resolve("gateway"))
        val dir = Files.createDirectory(role.resolve("one"))
        val quarantine = Files.createDirectory(dir.resolve(".llm-diagnostic-eviction"),
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        val file = Files.writeString(dir.resolve("trace.${UUID.randomUUID()}.jsonl"), "unfinished eviction")
        val id = Files.readAttributes(file, "unix:dev,ino")
        val claimed = quarantine.resolve("${id["dev"]}_${id["ino"]}.${file.fileName}")
        FileChannel.open(file, READ).use { reader ->
            Files.move(file, claimed)
            retention(root).capacity()
            assertEquals(0L, reader.size())
            assertFalse(Files.exists(claimed))
        }
        assertFalse(Files.exists(quarantine))
    }

    @Test @Timeout(45) fun `kill frees writer lease and only old proven orphans are reclaimed`(@TempDir root: Path) {
        val java = Path.of(System.getProperty("java.home"),"bin","java").toString()
        val cp = System.getProperty("surefire.test.class.path") ?: System.getProperty("java.class.path")
        val proc = ProcessBuilder(java,"-cp",cp,SpoolWriterProcess::class.java.name,root.toString())
            .redirectErrorStream(true).redirectOutput(root.resolve("writer.out").toFile()).start()
        val ready = root.resolve("ready")
        val logDir = root.resolve("gateway/previous")
        try {
            val until = System.nanoTime() + Duration.ofSeconds(12).toNanos()
            while (Files.notExists(ready) && proc.isAlive && System.nanoTime() < until) Thread.sleep(20)
            assertTrue(Files.exists(ready)) { Files.readString(root.resolve("writer.out")) }
            val temp = Path.of(Files.readString(ready))
            val current = Files.writeString(temp.parent.resolve("fresh.tmp"),"keep")
            val cutoff = Instant.now().minusSeconds(5)
            UploadWorkFiles.expire(root.resolve("uploads"),cutoff)
            val settings = settings(root)
            LogReportTransport(settings.endpoint, "gateway", settings.token).use { transport ->
                val cleanup = LogReportRecovery("gateway", settings, transport)
                fun scan() = cleanup.scan(root.resolve("gateway/one"), root.resolve("pull/gateway/one"),
                    mapOf("billing" to BillingShards.stemsFor(0, 1)))
                scan()
                assertTrue(Files.exists(temp) && Files.exists(logDir.resolve("billing.jsonl")))
                proc.destroyForcibly().waitFor()
                UploadWorkFiles.expire(root.resolve("uploads"),cutoff)
                scan()
                assertTrue(Files.notExists(temp) && Files.exists(current))
                val billing = filesInDirectory(logDir, "previous", setOf("billing")).single()
                assertTrue(billing.sealed)
                assertEquals("billing-evidence\n", Files.readString(billing.path))
                Files.delete(billing.path) // Simulate the Control confirmation tested with HTTP in LogReportRecoveryTest.
                scan()
                assertFalse(Files.exists(logDir))
            }
            UploadWorkFiles.expire(root.resolve("uploads"),Instant.now().plusSeconds(1))
            assertFalse(Files.exists(temp.parent))
        } finally { if (proc.isAlive) proc.destroyForcibly().waitFor() }
    }
}

/** Separate JVM so owner death is an actual OS lock release instead of a simulated mtime check. */
object SpoolWriterProcess {
    @JvmStatic fun main(args: Array<String>) {
        val root = Path.of(args.single())
        val dir = root.resolve("gateway/previous")
        val owner = DirectoryOwner.open(dir)
        val billing = Files.writeString(dir.resolve("billing.jsonl"),"billing-evidence\n")
        val temp = UploadWorkFiles.create("fixture-", ".tmp", root.resolve("uploads"))
        val old = FileTime.from(Instant.now().minusSeconds(30))
        Files.setLastModifiedTime(billing, old)
        Files.setLastModifiedTime(temp, old)
        Files.writeString(root.resolve("ready"),temp.toString())
        Thread.sleep(40_000)
        owner.close()
    }
}
