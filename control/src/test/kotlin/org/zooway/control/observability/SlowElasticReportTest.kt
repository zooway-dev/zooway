package org.zooway.control.observability

import com.sun.net.httpserver.HttpServer
import com.zaxxer.hikari.HikariDataSource
import org.zooway.common.observability.GatewayRequestId
import org.zooway.control.PostgresFixture
import org.zooway.control.billing.BillingLedgerTest
import org.zooway.control.config.InferenceRetention
import org.zooway.control.observability.external.ExternalObservability
import org.zooway.control.observability.fixture.RequestHistoryFixture
import org.zooway.control.observability.fixture.inferenceRecords
import org.zooway.control.observability.fixture.reportIngestion
import org.zooway.control.observability.fixture.requestArchives
import org.zooway.control.observability.fixture.traceService
import org.zooway.control.observability.inference.model.INFERENCE_READ_BATCH
import org.zooway.control.observability.ingest.ReportIngestionFacade
import java.net.InetSocketAddress
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.env.MockEnvironment
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.node.ObjectNode

internal class SlowElasticReportTest {
    private class Elastic(private val suffix: String, private val retained: Set<String> = emptySet()) : AutoCloseable {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val fail = AtomicBoolean()
        val calls = AtomicInteger()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        val env = MockEnvironment().withProperty("control.observability.mode","elk")
            .withProperty("control.elasticsearch.url","http://127.0.0.1:${server.address.port}")

        init {
            server.createContext("/") { ex ->
                calls.incrementAndGet()
                val request = ex.requestBody.readAllBytes().toString(Charsets.UTF_8)
                val slow = ex.requestURI.path.endsWith(suffix)
                if (slow) { entered.countDown(); release.await(8,TimeUnit.SECONDS) }
                val buckets = retained.filter { "\"$it\"" in request }.joinToString(",") { """{"key":"$it"}""" }
                val body = when {
                    ex.requestURI.path == "/_bulk" -> """{"items":[{"create":{"status":201}}]}"""
                    else -> """{"acknowledged":true,"hits":{"hits":[]},"aggregations":{"requests":{"buckets":[$buckets]}}}"""
                }.toByteArray()
                ex.sendResponseHeaders(if (slow && fail.get()) 503 else 200,body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            server.start()
        }
        override fun close() { release.countDown(); server.stop(0) }
    }

    private fun store(pg: PostgresFixture, es: Elastic, prepareIndices: Boolean = false): ReportIngestionFacade {
        val history = InferenceRetention(Duration.ofDays(30), keywordSearch = false)
        val ext = ExternalObservability(es.env, pg.mapper, history)
        if (prepareIndices) checkNotNull(ext.elastic).indices.prepare()
        return reportIngestion(pg.db, pg.tx, pg.mapper, traceService(pg.db, pg.mapper, ext.elastic),
            { error("unexpected billing") }, inferenceRecords(pg.db, pg.mapper, history, pg.tx, ext),
            RequestHistoryFixture(pg.db, history, pg.tx, ext), requestArchives(pg.db, history, pg.tx, ext))
    }

    private fun checkCorrection(pg: PostgresFixture, es: Elastic, store: ReportIngestionFacade, stream: String,
                                rejected: List<ObjectNode>, corrected: ObjectNode) {
        val segment = "b".repeat(64)
        val instance = UUID.randomUUID().toString()
        fun send(offset: Long, bytes: ByteArray) = store.receive("gateway", instance, stream, segment, offset, bytes)
        assertEquals(204, send(0, byteArrayOf(10)).status)
        val callsBefore = es.calls.get()
        val bad = rejected.joinToString("\n", postfix = "\n").toByteArray()
        assertEquals(422, assertThrows(ResponseStatusException::class.java) { send(1, bad) }.statusCode.value())
        assertEquals(callsBefore, es.calls.get(), "local rejection must precede every ES request")
        assertTrue(pg.db.queryForObject("""SELECT confirmed_offset=1 AND external_end=0 AND octet_length(external_sha256)=0
            FROM report_source WHERE instance=? AND stream=? AND segment=?""", Boolean::class.java, instance, stream, segment)!!)
        val fixed = (corrected.toString() + "\n").toByteArray()
        val saved = send(1, fixed)
        assertEquals(204, saved.status)
        assertEquals(1L + fixed.size, saved.offset)
        assertTrue(es.calls.get() > callsBefore)
        val callsAfter = es.calls.get()
        assertEquals(204, send(1, fixed).status)
        assertEquals(callsAfter, es.calls.get())
    }

    @Test fun `trace business rejection permits corrected bytes at the same confirmed offset`() {
        PostgresFixture.open().use { pg ->
            Elastic("/unused").use { es ->
                val store = store(pg, es)
                val now = Instant.now()
                val valid = pg.mapper.createObjectNode().put("schemaVersion", 2).put("service", "gateway")
                    .put("event", "counter").put("timestamp", now.toString())
                val later = now.plus(Duration.ofDays(5))
                checkCorrection(pg, es, store, "trace", listOf(valid, valid.deepCopy().put("timestamp", "not-a-time")), valid)
                checkCorrection(pg, es, store, "trace", listOf(valid.deepCopy().put("timestamp", later.toString())), valid)
                checkCorrection(pg, es, store, "trace", listOf(valid.deepCopy().put("startedAt", "bad-index-time")), valid)
                val badSummary = valid.deepCopy().put("event", "gateway_request_finished").put("api", "chat")
                    .put("requestId", GatewayRequestId.create(later)).put("attemptId", "a")
                checkCorrection(pg, es, store, "trace", listOf(badSummary), valid)
            }
        }
    }

    @Test fun `a rejected inference or archive piece leaves no ES writes or reservation`() {
        PostgresFixture.open().use { pg ->
            Elastic("/unused").use { es ->
                val store = store(pg, es)
                val now = Instant.now()
                val frame = pg.mapper.createObjectNode().put("schemaVersion", 2).put("service", "gateway")
                    .put("event", "chat_requesting").put("timestamp", now.toString()).put("requestId", GatewayRequestId.create(now))
                    .put("attemptId", "a").put("eventIndex", 0).put("piece", 0).put("complete", true).put("body", "YQ==")
                val piece = frame.deepCopy().put("event", "archive_piece").put("kind", "media_response").put("api", "async-image")
                    .put("archiveId", UUID.randomUUID().toString()).put("teamId", UUID.randomUUID().toString())
                    .put("userId", UUID.randomUUID().toString()).put("keyId", UUID.randomUUID().toString())
                for (invalid in listOf(frame.deepCopy().put("event", "unknown"), frame.deepCopy().put("bodyEncoding", "br"),
                    frame.deepCopy().put("bodyEncoding", "gzip"), piece.deepCopy().put("body", "Yg=="))) {
                    checkCorrection(pg, es, store, "inference", listOf(piece, invalid), frame)
                }
                val history = InferenceRetention(Duration.ofDays(30))
                pg.partitions(history).archives(now)
                requestArchives(pg.db, history, pg.tx).store(listOf(piece))
                checkCorrection(pg, es, store, "inference", listOf(piece.deepCopy().put("body", "Yg==")), frame)
            }
        }
    }

    @Test fun `slow external PUT releases the JDBC connection and row lock and only acknowledges successful storage`() {
        PostgresFixture.open().use { pg ->
            Elastic("/_bulk").use { es ->
                // Keep cold index setup outside the timeout for reaching the blocked bulk write.
                val store = store(pg, es, prepareIndices = true)
                val line = """{"schemaVersion":2,"service":"gateway","event":"counter","timestamp":"${Instant.now()}"}"""+"\n"
                val segment = "c".repeat(64)
                fun send(body: String) = store.receive("gateway","one","trace",segment,0,body.toByteArray())
                assertThrows(ResponseStatusException::class.java) { send("{bad-json}\n") }
                es.fail.set(true)
                val first = CompletableFuture.supplyAsync { send(line) }
                assertTrue(es.entered.await(3,TimeUnit.SECONDS))
                assertEquals(0,(pg.db.dataSource as HikariDataSource).hikariPoolMXBean.activeConnections)
                pg.tx.executeWithoutResult {
                    assertEquals(0L,pg.db.queryForObject("SELECT confirmed_offset FROM report_source WHERE segment=? FOR UPDATE NOWAIT",Long::class.java,segment))
                }
                val competing = send(line+"\n")
                assertEquals(409,competing.status)
                assertEquals(line.toByteArray().size.toLong(),competing.verifyEnd)
                es.release.countDown()
                assertThrows(ExecutionException::class.java) { first.get(3,TimeUnit.SECONDS) }
                assertEquals(0L,store.receive("gateway","one","trace",segment,0,null).offset)
                es.fail.set(false)
                assertEquals(204,send(line).status)
                assertEquals(204,send(line).status)
                assertEquals(1,pg.db.queryForObject("SELECT count(*) FROM report_batch",Int::class.java))
            }
        }
    }

    @Test fun `late TTFT moving a request behind the cursor cannot repeat it on the same page`() {
        val at = Instant.now().minus(Duration.ofDays(30))
        val ids = List(INFERENCE_READ_BATCH + 1) { GatewayRequestId.create(at) }
        val retained = setOf(ids.first(),ids.last())
        PostgresFixture.open().use { pg ->
            Elastic("/_search",retained).use { es ->
                val history = InferenceRetention(Duration.ofDays(45),keywordSearch=false)
                val ext = ExternalObservability(es.env,pg.mapper,history)
                val pages = RequestHistoryFixture(pg.db,history,pg.tx,ext)
                val queries = pages.queries(traceService(pg.db,pg.mapper,ext.elastic),inferenceRecords(pg.db,pg.mapper,history,pg.tx,ext))
                pg.partitions(history).requests(at.atZone(ZoneOffset.UTC).toLocalDate())
                pg.db.update("""INSERT INTO report_model_request(request_id,request_bucket,attempt_id,occurred_at,api,finished,attempt_stats)
                    SELECT id,?,'a',?,'chat',true,jsonb_build_object('a',jsonb_build_object('ttftMs',? - n))
                    FROM unnest(?::text[]) WITH ORDINALITY AS input(id,n)""",
                    at.epochSecond/10,java.sql.Timestamp.from(at),ids.size+1,ids.toTypedArray())
                val response = CompletableFuture.supplyAsync {
                    queries.requests(1,3,at.minusSeconds(1),at.plusSeconds(1),false,mapOf("sort" to "ttft_desc")) {}
                }
                assertTrue(es.entered.await(3,TimeUnit.SECONDS))
                pg.db.update("""UPDATE report_model_request SET attempt_stats='{"a":{"ttftMs":0}}'::jsonb
                    WHERE request_bucket=? AND request_id=?""",at.epochSecond/10,ids.first())
                es.release.countDown()
                val page = response.get(4,TimeUnit.SECONDS)
                assertEquals(listOf(ids.first(),ids.last()),page.items.map { it["requestId"] })
                assertEquals(2L,page.total)
            }
        }
    }

    @Test fun `portal full token counts follow the page retained by ES and its owner filter`() {
        PostgresFixture.open().use { pg ->
            val accounts = BillingLedgerTest.Accounts(pg)
            val at = accounts.accepted
            val ids = List(3) { GatewayRequestId.create(at) }
            val key = pg.apiKey(accounts.team)
            val user = pg.db.queryForObject("SELECT user_id FROM account_api_key WHERE id=?",UUID::class.java,key)!!
            pg.db.update("UPDATE account_user SET show_inference_logs=true WHERE id=?",user)
            Elastic("/_search",setOf(ids[1],ids[2])).use { es ->
                es.release.countDown()
                val history = InferenceRetention(Duration.ofDays(30),keywordSearch=false)
                pg.partitions(history).requests(at.atZone(ZoneOffset.UTC).toLocalDate())
                val ext = ExternalObservability(es.env,pg.mapper,history)
                val pages = RequestHistoryFixture(pg.db,history,pg.tx,ext)
                for ((index,id) in ids.withIndex()) {
                    val finish = accounts.finish(id,"last","A",index.toLong(),10,3)
                    val outcome = accounts.outcome(id,"last").put("keyId",key.toString()).put("attemptCount",1)
                    assertTrue(accounts.events.acceptBatch(listOf(finish,outcome)))
                    pages.store(listOf(outcome.deepCopy().put("event","gateway_request_finished").put("api","chat/completions")
                        .put("userId",if (index==2) UUID.randomUUID().toString() else user.toString())))
                }
                val queries = pages.queries(traceService(pg.db,pg.mapper,ext.elastic),
                    inferenceRecords(pg.db,pg.mapper,history,pg.tx,ext))
                val page = queries.ownRequests(user,accounts.team,1,1,at.minusSeconds(1),at.plusSeconds(5)) {}
                assertEquals(1L,page.total)
                assertEquals(ids[1],page.items.single()["requestId"])
                assertEquals(14L,page.items.single()["usageTokens"])
                assertFalse(page.items.single().containsKey("lookup_usage"))
                fun filtered(number: Int = 1, model: String = accounts.customer, selected: UUID = key, outcome: String = "unknown") =
                    queries.ownRequests(user,accounts.team,number,1,at.minusSeconds(1),at.plusSeconds(5),model,selected,outcome) {}
                assertEquals(ids[1], filtered().items.single()["requestId"])
                val second = filtered(2)
                assertTrue(second.items.isEmpty())
                assertEquals(1L, second.total)
                assertEquals(0L, filtered(model = "not-this-model").total)
                assertEquals(0L, filtered(selected = UUID.randomUUID()).total)
                assertEquals(0L, filtered(outcome = "ok").total)
            }
        }
    }

    @Test fun `portal loses access during ES lookup without pinning a primary connection`() {
        PostgresFixture.open().use { pg ->
            Elastic("/_search").use { es ->
                val history = InferenceRetention(Duration.ofDays(30),keywordSearch=false)
                val ext = ExternalObservability(es.env,pg.mapper,history)
                val pages = RequestHistoryFixture(pg.db,history,pg.tx,ext)
                val queries = pages.queries(traceService(pg.db,pg.mapper,ext.elastic),inferenceRecords(pg.db,pg.mapper,history,pg.tx,ext))
                val team = UUID.randomUUID()
                val user = UUID.randomUUID()
                pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'reader')",team)
                pg.db.update("INSERT INTO account_user(id,login,password_hash,show_inference_logs) VALUES (?,'reader','test',true)",user)
                pg.db.update("INSERT INTO account_member(team_id,user_id) VALUES (?,?)",team,user)
                val at = Instant.now().minusSeconds(5)
                pg.partitions(history).requests(LocalDate.now(ZoneOffset.UTC))
                pg.db.update("""INSERT INTO report_model_request(request_id,request_bucket,attempt_id,occurred_at,
                    team_id,user_id,key_id,api,finished) VALUES (?,?,'a',?, ?,?,'key','chat',true)""",
                    GatewayRequestId.create(at),at.epochSecond/10,java.sql.Timestamp.from(at),team.toString(),user.toString())
                val response = CompletableFuture.supplyAsync { queries.ownRequests(user,team,1,10,at.minusSeconds(1),at.plusSeconds(1)) {} }
                assertTrue(es.entered.await(3,TimeUnit.SECONDS))
                assertEquals(0,(pg.db.dataSource as HikariDataSource).hikariPoolMXBean.activeConnections)
                pg.db.update("UPDATE account_member SET deleted=true WHERE user_id=? AND team_id=?",user,team)
                es.release.countDown()
                val denied = assertThrows(ExecutionException::class.java) { response.get(3,TimeUnit.SECONDS) }
                assertEquals(404,(denied.cause as ResponseStatusException).statusCode.value())
            }
        }
    }
}
