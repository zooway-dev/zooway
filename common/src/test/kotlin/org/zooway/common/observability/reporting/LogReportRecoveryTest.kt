package org.zooway.common.observability.reporting

import com.sun.net.httpserver.HttpServer
import org.zooway.common.config.ControlClientSettings
import org.zooway.common.config.LocalDiskSettings
import org.zooway.common.config.LogReportingSettings
import org.zooway.common.files.DirectoryOwner
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.convert.ApplicationConversionService
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment

internal class LogReportRecoveryTest {
    private fun settings(url: URI): LogReportingSettings {
        val env = StandardEnvironment().apply {
            conversionService = ApplicationConversionService()
            propertySources.addFirst(MapPropertySource("test", mapOf("ZOOWAY_LOG_REPORT_TOKEN" to "t".repeat(32))))
        }
        return LogReportingSettings(env, ControlClientSettings(url, "", Duration.ofSeconds(1), Duration.ofSeconds(1)), LocalDiskSettings(env))
    }

    @Test fun `prepared missing epoch resumes from its verified manifest but unprepared loss stays fenced`(@TempDir root: Path) {
        val config = settings(URI.create("http://127.0.0.1:1"))
        val pool = org.zooway.common.slots.SlotPool("cluster","gateway")
        val grant = org.zooway.common.slots.SlotGrant(pool,0,1,UUID.randomUUID(),"recovery",1,"old",20000,
            tailReady=true, directoryRequired=true)
        LogReportTransport(config.endpoint, "gateway", config.token).use { transport ->
            val dir = grant.directory(root)
            assertThrows(IllegalStateException::class.java) { snapshotSlot(dir, grant, root, config, transport, true) }
            val prepared = grant.copy(directoryRequired=false)
            assertTrue(snapshotSlot(dir, prepared, root, config, transport, true).clean(false, false))
            val missing = org.zooway.common.slots.SlotFile("billing-0.jsonl","",1,0,"a".repeat(64))
            assertThrows(java.nio.file.NoSuchFileException::class.java) {
                snapshotSlot(dir, prepared.copy(manifest=listOf(missing)), root, config, transport, true)
            }
        }
    }

    @Test @Timeout(10)
    fun `targeted recovery uses the supplied identity and only the selected shards`(@TempDir root: Path) {
        val dir = root.resolve("saved-directory")
        DirectoryOwner.open(dir).use {
            for (shard in 0..1) {
                val file = Files.writeString(dir.resolve("billing-$shard.jsonl"), "shard $shard\n")
                Files.setLastModifiedTime(file, FileTime.fromMillis(1000))
            }
        }
        val bodies = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/internal/observability/logs/gateway/original-id/billing/") { exchange ->
            exchange.use {
                val bytes = it.requestBody.readAllBytes()
                if (it.requestMethod == "PUT") bodies.add(bytes.decodeToString())
                it.responseHeaders.set("Upload-Offset", bytes.size.toString())
                it.sendResponseHeaders(if (bytes.isEmpty()) 404 else 204, -1)
            }
        }
        server.start()
        try {
            val settings = settings(URI.create("http://127.0.0.1:${server.address.port}"))
            LogReportTransport(settings.endpoint, "gateway", settings.token).use { transport ->
                DirectoryOwner.ifAbandoned(dir) {
                    LogReportRecovery("gateway", settings, transport).recover(it, "original-id",
                        mapOf("billing" to setOf("billing-1")), emptySet())
                }
            }
            assertEquals(listOf("shard 1\n"), bodies)
            assertEquals(listOf("billing-0.jsonl"), filesInDirectory(dir, "original-id", BillingShards.stemsFor(0, 1)).map { it.path.fileName.toString() })
        } finally { server.stop(0) }
    }

    @Test @Timeout(20)
    fun `abandoned volume resumes the previous identity and retries the same bytes before deleting the last segment`(@TempDir root: Path) {
        val push = root.resolve("gateway/current")
        val pull = root.resolve("pull/gateway/current")
        val old = push.resolveSibling("old-pid")
        val live = push.resolveSibling("live")
        val names = listOf("billing-0.jsonl", "billing-15.${UUID.randomUUID()}.jsonl", "billing.1.jsonl", "billing.jsonl")
        val expected = DirectoryOwner.open(old).use {
            names.associate { name ->
                val file = Files.writeString(old.resolve(name), "first $name\nsecond $name\n")
                Files.setLastModifiedTime(file, FileTime.fromMillis(1000))
                val id = ReportSource(file).use { source -> source.availableBytes(ByteArray(128)); source.segment!! }
                id to Files.readString(file)
            }
        }
        val (interrupted, contents) = expected.entries.first()
        val prefix = contents.substringBefore('\n') + "\n"
        val committed = ConcurrentHashMap(mapOf(interrupted to prefix))
        val retries = CopyOnWriteArrayList<Pair<Long, String>>()
        val dropAck = AtomicBoolean(true)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/internal/observability/logs/gateway/old-pid/billing/") { exchange ->
            exchange.use {
                val id = it.requestURI.path.substringAfterLast('/')
                val before = committed[id].orEmpty()
                it.responseHeaders.set("Upload-Framing", "jsonl")
                if (it.requestMethod == "HEAD") {
                    it.responseHeaders.set("Upload-Offset", before.length.toString())
                    it.sendResponseHeaders(if (before.isEmpty()) 404 else 200, -1)
                    return@use
                }
                val start = it.requestHeaders.getFirst("Upload-Offset").toLong()
                val payload = it.requestBody.readAllBytes().decodeToString()
                if (id == interrupted) retries.add(start to payload)
                committed[id] = before.take(start.toInt()) + payload
                if (id == interrupted && dropAck.get()) return@use // Accepted bytes, connection closes before the 204.
                it.responseHeaders.set("Upload-Offset", committed.getValue(id).length.toString())
                it.sendResponseHeaders(204, -1)
            }
        }
        server.start()
        try {
            val url = URI.create("http://127.0.0.1:${server.address.port}")
            val settings = settings(url)
            LogReportTransport(url, "gateway", settings.token).use { transport ->
                val recovery = LogReportRecovery("gateway", settings, transport)
                val streams = mapOf("billing" to BillingShards.stemsFor(0, 1))
                DirectoryOwner.open(live).use {
                    val other = Files.writeString(live.resolve("billing-0.jsonl"), "still writing\n")
                    recovery.scan(push, pull, streams)
                    assertEquals(expected, committed)
                    assertEquals(1, filesInDirectory(old, "old-pid", streams.getValue("billing")).size)
                    dropAck.set(false)
                    recovery.scan(push, pull, streams)
                    assertTrue(Files.notExists(old))
                    assertEquals("still writing\n", Files.readString(other))
                }
            }
            assertTrue(retries.size >= 2)
            assertEquals(setOf(prefix.length.toLong() to contents.removePrefix(prefix)), retries.toSet())
            assertEquals(expected, committed)
        } finally { server.stop(0) }
    }
}
