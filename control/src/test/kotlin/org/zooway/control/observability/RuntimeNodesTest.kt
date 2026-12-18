package org.zooway.control.observability

import org.zooway.common.observability.RuntimeNodeSample
import org.zooway.control.PostgresFixture
import org.zooway.control.observability.nodes.NodeSampleManager
import org.zooway.control.observability.nodes.NodeSampleRepo
import org.zooway.control.observability.nodes.RuntimeNodesService
import org.zooway.control.reporting.RuntimeNodeHistoryQuery
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.env.MockEnvironment
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.node.ObjectNode

internal class RuntimeNodesTest {
    private fun RuntimeNodesService.store(sample: RuntimeNodeSample, now: Instant) = storeBatch(listOf(sample), now)
    private val today = LocalDate.parse("2026-10-28")
    private val now = today.atStartOfDay(ZoneId.systemDefault()).plusMinutes(3).toInstant()
    private val id = UUID.randomUUID()
    private fun sample(at: Instant, cpu: Int, boot: UUID = id) = RuntimeNodeSample(boot, at, listOf("gateway","protocol","control"),
        mapOf("instance" to boot.toString(), "hostMetrics" to mapOf("cpuPct" to cpu), "jvm" to mapOf("heapUsedMb" to 40),
            "netty" to mapOf("eventLoop" to mapOf("pendingTasks" to cpu))))

    @Test fun `replayed node report updates the routing sample once without recording a model request`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val nodes = RuntimeNodesService(NodeSampleManager(NodeSampleRepo(pg.db), pg.tx), pg.mapper)
            val taken = Instant.now()
            pg.partitions().nodes(taken.atZone(ZoneId.systemDefault()).toLocalDate())
            val base = sample(taken, 2)
            val micros = taken.epochSecond * 1_000_000 + taken.nano / 1_000
            val channel = mapOf("endpoint" to "probe-1", "api" to "chat/completions",
                "values" to listOf(listOf(micros - 1, 15), listOf(micros, 22)))
            val report = RuntimeNodeSample(id, taken, base.modules(), base.data() + ("netty" to mapOf("routingTtft" to listOf(channel))))
            repeat(2) { nodes.store(report, taken) }
            assertEquals(listOf(22, 15), pg.db.queryForList("""SELECT (v->>1)::int FROM routing_ttft_recent,
                jsonb_array_elements(samples) AS s(v) WHERE endpoint_id='probe-1' ORDER BY (v->>0)::bigint DESC""", Int::class.java))
            assertEquals(false, pg.db.queryForObject("""SELECT jsonb_exists(data->'netty','routingTtft') FROM runtime_node_sample
                WHERE boot_id=?""", Boolean::class.java, id))
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM report_model_request", Int::class.java))
        }
    }

    @Test fun `a stopped JVM and its original spike are queryable across UTC midnight for 72 full hours`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val nodes = RuntimeNodesService(NodeSampleManager(NodeSampleRepo(pg.db), pg.tx), pg.mapper)
            val nodeHistory = RuntimeNodeHistoryQuery(pg.reporting, pg.mapper, MockEnvironment())
            pg.partitions().nodes(today)
            val retired = UUID.randomUUID()
            val oldest = now.minusSeconds(72*3600)
            val spike = now.minusSeconds(48*3600 + 185)
            nodes.store(sample(oldest.minusSeconds(1), 99, retired), now)
            nodes.store(sample(oldest, 2, retired), now)
            for (seconds in listOf(0L,15L,30L)) nodes.store(sample(spike.plusSeconds(seconds), if (seconds == 15L) 87 else 6, retired), now)
            nodes.store(sample(spike.plusSeconds(15), 1, retired), now)
            nodes.store(sample(now, 3), now)
            assertThrows(ResponseStatusException::class.java) { nodes.store(sample(now.plusSeconds(46), 2), now) }
            fun rows(page: Map<String,Any?>) = (page["nodes"] as List<*>).map { it as ObjectNode }.associateBy { it.path("bootId").asString() }
            val overview = rows(nodeHistory.overview(now))
            assertEquals("healthy", overview.getValue(id.toString()).path("status").asString())
            val old = overview.getValue(retired.toString())
            assertEquals("offline", old.path("status").asString())
            assertEquals(3, old.path("series").size())
            assertEquals(87, old.path("netty").path("eventLoop").path("maxPendingTasks").asInt())
            val wide = nodeHistory.overview(now, oldest, now)
            assertEquals("peak-15m", wide["seriesMode"])
            val history = rows(wide).getValue(retired.toString()).path("series")
            assertEquals(listOf(2,6,87), history.values().map { it.path("cpu").asInt() })
            val detail = nodeHistory.overview(now, spike.minusSeconds(1), spike.plusSeconds(30))
            assertEquals("raw", detail["seriesMode"])
            val series = rows(detail).getValue(retired.toString()).path("series")
            assertEquals(listOf(6,87,6), series.values().map { it.path("cpu").asInt() })
            assertEquals(spike.toString(), series.path(0).path("sampledAt").asString())
            assertThrows(ResponseStatusException::class.java) { nodeHistory.overview(now, now, oldest) }
            assertThrows(ResponseStatusException::class.java) { nodeHistory.overview(now, oldest) }
        }
    }

    @Test fun `concurrent maintainers keep the boundary day and drop only whole expired local partitions`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val nodes = RuntimeNodesService(NodeSampleManager(NodeSampleRepo(pg.db), pg.tx), pg.mapper)
            val midnight = today.minusDays(3).atStartOfDay(ZoneId.systemDefault()).toInstant()
            pg.tx.executeWithoutResult {
                pg.db.execute("SET LOCAL TIME ZONE 'Asia/Shanghai'")
                pg.partitions().nodes(today.minusDays(1))
            }
            nodes.store(sample(midnight.minusSeconds(1), 1), midnight)
            nodes.store(sample(midnight, 2), midnight)
            fun tables() = pg.db.queryForList("SELECT tableoid::regclass::text FROM runtime_node_sample ORDER BY sampled_at", String::class.java)
            assertEquals(listOf("runtime_node_d_20261024","runtime_node_d_20261025"), tables())
            pg.db.dataSource!!.connection.use { reader ->
                reader.autoCommit = false
                // A report on the parent can delay creation of a future day. The current partition still accepts samples.
                reader.createStatement().use { it.execute("SELECT 1 FROM runtime_node_sample LIMIT 1") }
                pg.partitions().nodes(today)
                nodes.store(sample(now, 3), now)
                reader.rollback()
                reader.createStatement().use { it.execute("SELECT 1 FROM ONLY runtime_node_d_20261024") }
                pg.partitions().nodes(today)
                assertEquals(true, pg.db.queryForObject("""SELECT to_regclass('runtime_node_d_20261024') IS NOT NULL
                    AND to_regclass('runtime_node_d_20261030') IS NOT NULL""", Boolean::class.java))
                reader.rollback()
            }
            Executors.newFixedThreadPool(2).use { pool ->
                pool.invokeAll(List(2) { Callable { pg.partitions().nodes(today) } }).forEach { it.get() }
            }
            assertEquals(listOf("runtime_node_d_20261025","runtime_node_d_20261028"), tables())
            assertEquals(true, pg.db.queryForObject("SELECT to_regclass('runtime_node_d_20261024') IS NULL", Boolean::class.java))
            assertEquals(6, pg.db.queryForObject("SELECT count(*) FROM pg_inherits WHERE inhparent='runtime_node_sample'::regclass", Int::class.java))
            nodes.store(sample(now.plusSeconds(24*3600), 3), now.plusSeconds(24*3600))
            assertTrue(tables().contains("runtime_node_d_20261029"))
        }
    }

    @Test fun `batched samples keep their original clocks and peaks through a replay and reject a partial bad batch`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val nodes = RuntimeNodesService(NodeSampleManager(NodeSampleRepo(pg.db), pg.tx), pg.mapper)
            val nodeHistory = RuntimeNodeHistoryQuery(pg.reporting, pg.mapper, MockEnvironment())
            pg.partitions().nodes(today)
            val batch = listOf(6,90,4,3).mapIndexed { i, cpu ->
                val s = sample(now.plusSeconds(i * 15L), cpu)
                RuntimeNodeSample(id, s.sampledAt(), s.modules(), s.data() + ("reportIntervalMs" to 60_000))
            }
            assertThrows(ResponseStatusException::class.java) { nodes.storeBatch(batch + null, now.plusSeconds(45)) }
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM runtime_node_sample", Int::class.java))
            repeat(2) { nodes.storeBatch(batch, now.plusSeconds(45)) }
            fun latest(at: Instant) = (nodeHistory.overview(at)["nodes"] as List<*>).single() as ObjectNode
            val node = latest(now.plusSeconds(120))
            assertEquals("healthy",node.path("status").asString())
            val points = node.path("series").values()
            assertEquals(listOf(6,90,4,3),points.map { it.path("cpu").asInt() })
            val label = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss XXX").withZone(ZoneId.systemDefault()).format(now)
            assertEquals(label,points.first().path("t").asString())
            assertEquals("offline", latest(now.plusSeconds(136)).path("status").asString())
        }
    }
}
