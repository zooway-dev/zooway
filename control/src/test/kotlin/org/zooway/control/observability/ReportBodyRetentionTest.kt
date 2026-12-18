package org.zooway.control.observability

import org.zooway.control.PostgresFixture
import org.zooway.control.config.DeploymentTime
import org.zooway.control.config.InferenceRetention
import org.zooway.control.observability.fixture.RequestHistoryFixture
import org.zooway.control.observability.fixture.inferenceRecords
import org.zooway.control.observability.fixture.reportIngestion
import org.zooway.control.observability.fixture.requestArchives
import org.zooway.control.observability.fixture.traceService
import org.zooway.control.observability.ingest.ReportReceipt
import java.io.ByteArrayOutputStream
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.Base64
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.node.ObjectNode

internal class ReportBodyRetentionTest {
    private val history = InferenceRetention(Duration.ofDays(3))
    private val midnight = LocalDate.now(DeploymentTime.zone).atStartOfDay(DeploymentTime.zone).toInstant()

    @Test fun `invalid retention is rejected before startup can drop any partition`() {
        for (duration in listOf(Duration.ZERO, Duration.ofSeconds(-1))) {
            assertThrows(IllegalArgumentException::class.java) { InferenceRetention(duration) }
        }
    }

    private class Receiver(val pg: PostgresFixture, history: InferenceRetention) {
        val archives = requestArchives(pg.db, history, pg.tx)
        val inference = inferenceRecords(pg.db, pg.mapper, history, pg.tx)
        val store = reportIngestion(pg.db, pg.tx, pg.mapper, traceService(pg.db, pg.mapper),
            { error("Unexpected billing event") }, inference, RequestHistoryFixture(pg.db, history, pg.tx), archives)

        fun send(source: String, vararg events: ObjectNode): ReportReceipt {
            val bytes = events.joinToString("\n", postfix = "\n") { pg.mapper.writeValueAsString(it) }.toByteArray()
            return store.receive("gateway", source, "inference", "a".repeat(64), 0, bytes).also {
                assertEquals(ReportReceipt(204, bytes.size.toLong()), it)
            }
        }
    }

    private fun race(first: () -> Unit, second: () -> Unit) {
        val gate = CyclicBarrier(2)
        Executors.newFixedThreadPool(2).use { pool ->
            val calls = listOf(first, second).map { run -> pool.submit(Callable { gate.await(); run() }) }
            calls.forEach { it.get(15, TimeUnit.SECONDS) }
        }
    }

    private fun archive(pg: PostgresFixture, kind: String): ObjectNode {
        val id = UUID.randomUUID().toString()
        val event = pg.mapper.createObjectNode().put("schemaVersion", 2).put("event", "archive_piece").put("service", "gateway")
            .put("archiveId", id).put("teamId", id).put("userId", id).put("keyId", id).put("requestId", "r").put("attemptId", "a")
            .put("kind", kind).put("api", "archive").put("timestamp", midnight.minus(Duration.ofDays(60)).toString())
        if (kind.startsWith("realtime_")) event.put("frame", 0)
        return event
    }

    private fun piece(event: ObjectNode, n: Int, text: String, complete: Boolean) = event.deepCopy()
        .put("piece", n).put("body", Base64.getEncoder().encodeToString(text.toByteArray())).put("complete", complete)

    @Test fun `file media and audio uploaded across midnight keep one receipt and replay cannot extend retention`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val maintenance = pg.partitions(history)
            maintenance.archives(midnight)
            val a = Receiver(pg, history)
            val b = Receiver(pg, history)
            val events = listOf("batch_upload", "media_response", "realtime_input").map { archive(pg, it) }
            val heads = events.map { piece(it, 0, "a", false) }.toTypedArray()
            val tails = events.map { piece(it, 2, "c", true) }.toTypedArray()
            val middle = events.map { piece(it, 1, "b", false) }.toTypedArray()
            val first = midnight.minusSeconds(1)
            // Change only this fixture's database clock default. Both receivers use the production ingestion path.
            pg.db.execute("ALTER TABLE report_archive ALTER COLUMN create_time SET DEFAULT TIMESTAMPTZ '$first'")
            a.send("first", *heads)
            pg.db.execute("ALTER TABLE report_archive ALTER COLUMN create_time SET DEFAULT TIMESTAMPTZ '${midnight.plusSeconds(1)}'")
            b.send("tail", *tails)
            assertTrue(a.archives.list(null, "r", null, "0", 10).all { it.pieces == 1L && !it.complete })
            race({ a.send("late-a", *middle) }, { b.send("late-b", *middle) })
            b.send("first", *heads)
            val items = a.archives.list(null, "r", null, "0", 10)
            assertEquals(3, items.size)
            for (item in items) {
                assertEquals(first, item.archivedAt)
                assertEquals(first.plus(history.retention), item.expiresAt)
                assertTrue(item.complete)
                assertEquals("abc", ByteArrayOutputStream().also { a.archives.write(item, it) }.toString(Charsets.UTF_8))
            }
            assertEquals(9, pg.db.queryForObject("SELECT count(*) FROM report_archive_piece WHERE archived_at=?", Int::class.java, java.sql.Timestamp.from(first)))
            // A rewritten two-row INSERT can return SUCCESS_NO_INFO for both a new fragment and a conflict.
            val conflict = assertThrows(ResponseStatusException::class.java) { a.send("conflict",
                piece(events[0], 3, "fresh", false), piece(events[0], 1, "changed", false)) }
            assertEquals(422, conflict.statusCode.value())
            assertEquals(9, pg.db.queryForObject("SELECT count(*) FROM report_archive_piece",Int::class.java))
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM report_source WHERE instance='conflict'", Int::class.java))
            val current = piece(archive(pg, "media_request"), 0, "new", true)
            race({ a.send("new-a", current) }, { b.send("new-b", current) })
            maintenance.archives(midnight.plus(history.retention))
            b.send("first", *heads)
            b.send("late-a", *middle)
            assertEquals(1, pg.db.queryForObject("SELECT count(*) FROM report_archive", Int::class.java))
            assertEquals(1, pg.db.queryForObject("SELECT count(*) FROM report_archive_piece", Int::class.java))
        }
    }

    @Test fun `SSE split across days survives a late fragment and two independent replays including a changed timestamp`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            pg.partitions(history).inference(midnight)
            val a = Receiver(pg, history)
            val b = Receiver(pg, history)
            val event = pg.mapper.createObjectNode().put("schemaVersion", 2).put("service", "protocol").put("event", "sse_chunk")
                .put("requestId", "cross-day").put("attemptId", "a").put("eventIndex", 7)
            val head = piece(event, 0, "始", false).put("timestamp", midnight.minusNanos(1).toString())
            val middle = piece(event, 1, "中", false).put("timestamp", midnight.toString())
            val tail = piece(event, 2, "终", true).put("timestamp", midnight.plusSeconds(1).toString())
            a.send("head", head)
            b.send("tail", tail)
            race({ a.send("late-a", middle) }, { b.send("late-b", middle) })
            b.send("head", head)
            b.send("changed-clock", head.deepCopy().put("timestamp", midnight.plusSeconds(5).toString()))
            val rendered = (a.inference.page("cross-day", "0", 10)["events"] as List<*>).single() as ObjectNode
            assertTrue(rendered.path("complete").booleanValue())
            val logText = rendered.path("logText")
            assertTrue(logText.isString)
            assertEquals("始中终", logText.stringValue())
            assertEquals(listOf(1, 2), pg.db.queryForList(
                "SELECT count(*) FROM report_inference_piece GROUP BY tableoid ORDER BY count(*)", Int::class.java))
            val expired = head.deepCopy().put("eventIndex", 8).put("timestamp", Instant.now().minus(history.retention).minusSeconds(60).toString())
            a.send("expired", expired)
            assertEquals(1, pg.db.queryForObject("SELECT sum(expired_events) FROM report_batch", Int::class.java))
            val future = head.deepCopy().put("timestamp", midnight.plus(Duration.ofDays(5)).toString())
            assertEquals(422, assertThrows(ResponseStatusException::class.java) { a.send("bad-clock", future) }.statusCode.value())
        }
    }

    @Test fun `two Control transactions first see opposite ends of the same file on different local dates`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            pg.partitions(history).archives(midnight)
            pg.db.execute("""ALTER TABLE report_archive ALTER COLUMN create_time
                SET DEFAULT current_setting('fixture.received_at')::timestamptz""")
            val a = Receiver(pg, history)
            val b = Receiver(pg, history)
            val file = archive(pg, "batch_upload")
            fun submit(node: Receiver, source: String, at: Instant, part: ObjectNode) = pg.tx.executeWithoutResult {
                pg.db.queryForObject("SELECT set_config('fixture.received_at',?,true)", String::class.java, at.toString())
                node.send(source, part)
            }
            race({ submit(a, "before", midnight.minusSeconds(1), piece(file, 0, "a", false)) },
                { submit(b, "after", midnight.plusSeconds(1), piece(file, 1, "b", true)) })
            val item = a.archives.list(null, "r", null, "0", 10).single()
            assertTrue(item.complete)
            assertTrue(item.archivedAt in setOf(midnight.minusSeconds(1), midnight.plusSeconds(1)))
            assertEquals("ab", ByteArrayOutputStream().also { b.archives.write(item, it) }.toString(Charsets.UTF_8))
            assertEquals(1, pg.db.queryForObject("SELECT count(DISTINCT tableoid) FROM report_archive_piece", Int::class.java))
        }
    }

    @Test fun `reader on expired archive bytes defers both partitions and maintenance retries without deleting active days`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val maintenance = pg.partitions(history)
            maintenance.archives(midnight)
            val a = Receiver(pg, history)
            pg.db.execute("ALTER TABLE report_archive ALTER COLUMN create_time SET DEFAULT TIMESTAMPTZ '${midnight.minusSeconds(1)}'")
            a.send("one", piece(archive(pg, "media_response"), 0, "x", true))
            val manifest = pg.db.queryForObject("SELECT tableoid::regclass::text FROM report_archive", String::class.java)!!
            val bytes = pg.db.queryForObject("SELECT tableoid::regclass::text FROM report_archive_piece", String::class.java)!!
            pg.db.update("UPDATE report_archive SET deleted=true")
            pg.db.update("UPDATE report_archive_piece SET deleted=true")
            fun attached(name: String) = pg.db.queryForObject("SELECT to_regclass(?) IS NOT NULL", Boolean::class.java, name)
            val expireAt = midnight.plus(history.retention)
            maintenance.archives(expireAt.minusSeconds(1))
            Executors.newSingleThreadExecutor().use { other ->
                pg.tx.executeWithoutResult {
                    pg.db.execute("LOCK TABLE $bytes IN ACCESS SHARE MODE")
                    other.submit { maintenance.archives(expireAt) }.get(15, TimeUnit.SECONDS)
                    assertEquals(true, attached(manifest))
                    assertEquals(true, attached(bytes))
                }
            }
            maintenance.archives(expireAt)
            assertEquals(false, attached(manifest))
            assertEquals(false, attached(bytes))
        }
    }
}
