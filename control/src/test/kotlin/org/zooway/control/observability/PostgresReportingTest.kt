package org.zooway.control.observability

import org.zooway.common.observability.GatewayRequestId
import org.zooway.control.PostgresFixture
import org.zooway.control.billing.wallet.BillingAlertQuery
import org.zooway.control.config.BillingAlertSettings
import org.zooway.control.config.InferenceRetention
import org.zooway.control.customerrate.customerRateService
import org.zooway.control.observability.archive.TraceService
import org.zooway.control.observability.fixture.inferenceRecords
import org.zooway.control.observability.fixture.reportIngestion
import org.zooway.control.observability.fixture.requestArchives
import org.zooway.control.observability.fixture.traceService
import org.zooway.control.observability.inference.model.PortalDelivery
import org.zooway.control.observability.ingest.ReportIngestionFacade
import org.zooway.control.observability.ingest.ReportReceipt
import org.zooway.control.observability.local.LocalObservationIndex
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Base64
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.node.ObjectNode

internal class PostgresReportingTest {
    private fun store(pg: PostgresFixture, traces: TraceService): ReportIngestionFacade {
        val events = pg.billingEvents()
        val retention = Duration.ofDays(30)
        return reportIngestion(pg.db, pg.tx, pg.mapper, traces, events::acceptBatch, inferenceRecords(pg.db, pg.mapper, InferenceRetention(retention), pg.tx),
            pg.requestHistory(retention), requestArchives(pg.db, InferenceRetention(retention), pg.tx))
    }

    private val reportedAt = java.time.Instant.now().minusSeconds(5)
    private fun finish(request: String, reason: String = "done"): String =
        """{"schemaVersion":2,"service":"protocol","event":"attempt_finished","timestamp":"${reportedAt.plusSeconds(1)}","startedAt":"$reportedAt","requestId":"$request","attemptId":"one","publicModel":"闪电","endpointId":"endpoint-a","reason":"$reason","usageFinal":true,"reconciliation":{"status":"consistent","inputTokens":10,"cacheHitTokens":3,"cacheMissTokens":7,"outputTokens":2,"totalTokens":12}}""" + "\n"

    @Test fun `history drops whole expired UTC days and keeps the newest days writable during a reader lock`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val today = LocalDate.now(ZoneOffset.UTC)
            val maintenance = pg.partitions(InferenceRetention(Duration.ofDays(45)))
            maintenance.requests(today.minusDays(1))
            pg.db.update("""INSERT INTO report_model_request(request_id,request_bucket,attempt_id,occurred_at,api,deleted)
                SELECT 'old-'||n,?,'a',now(),'openai-chat',n%2=0 FROM generate_series(1,2) n""", today.minusDays(46).toEpochDay()*8640)
            pg.db.update("""INSERT INTO report_model_request(request_id,request_bucket,attempt_id,occurred_at,api,deleted)
                VALUES ('keep',?,'a',now(),'openai-chat',false),('keep-deleted',?,'a',now(),'openai-chat',true)""",
                today.minusDays(40).toEpochDay()*8640, today.minusDays(40).toEpochDay()*8640)
            fun remaining() = pg.db.queryForList("SELECT request_id FROM report_model_request ORDER BY request_id", String::class.java)
            Executors.newSingleThreadExecutor().use { otherPod ->
                pg.tx.executeWithoutResult {
                    val oldTable = "report_request_d_" + today.minusDays(46).toString().replace("-", "")
                    pg.db.queryForObject("SELECT request_id FROM $oldTable WHERE request_id='old-2' FOR UPDATE", String::class.java)
                    otherPod.submit { maintenance.requests(today) }.get(15, TimeUnit.SECONDS)
                    assertEquals(4, remaining().size)
                }
            }
            maintenance.requests(today)
            assertEquals(listOf("keep", "keep-deleted"), remaining())
        }
    }

    @Test fun `archive expiration removes the old receipt and its chunks and keeps a newly received backlog`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val retention = InferenceRetention(Duration.ofDays(30))
            val maintenance = pg.partitions(retention)
            maintenance.archives(Instant.now().minus(Duration.ofDays(2)))
            val archives = requestArchives(pg.db, retention, pg.tx)
            val fresh = UUID.randomUUID()
            val expired = UUID.randomUUID()
            val owner = UUID.randomUUID()
            val captured = Instant.now().minus(Duration.ofDays(60)).toString()
            val raw = byteArrayOf(42)
            val entry = pg.mapper.createObjectNode().put("timestamp", captured).put("archiveId", fresh.toString())
                .put("requestId", "request").put("attemptId", "call").put("teamId", owner.toString())
                .put("userId", owner.toString()).put("keyId", owner.toString()).put("service", "gateway")
                .put("api", "files").put("kind", "batch_upload").put("piece", 0).put("complete", true)
                .put("body", Base64.getEncoder().encodeToString(raw))
            archives.store(listOf(entry))
            pg.db.update("""INSERT INTO report_archive(id,request_id,attempt_id,team_id,user_id,key_id,api,kind,occurred_at,create_time)
                SELECT ?,request_id,attempt_id,team_id,user_id,key_id,api,kind,occurred_at,now()-interval '31 days'
                FROM report_archive WHERE id=?""", expired, fresh)
            pg.db.update("""INSERT INTO report_archive_piece(archive_id,archived_at,piece,body,bytes,digest,complete)
                SELECT a.id,a.create_time,piece,body,bytes,digest,complete FROM report_archive_piece
                JOIN report_archive a ON a.id=? WHERE archive_id=?""", expired, fresh)
            maintenance.archives(Instant.now())
            assertEquals(listOf(fresh), pg.db.queryForList("SELECT id FROM report_archive", UUID::class.java))
            assertEquals(listOf(fresh), pg.db.queryForList("SELECT archive_id FROM report_archive_piece", UUID::class.java))
        }
    }

    @Test fun `paged inference joins split UTF-8 pieces across replay and identifies incomplete events`() {
        PostgresFixture.open().use { pg ->
            val retention = InferenceRetention(Duration.ofHours(2))
            pg.partitions(retention).inference(Instant.now())
            val data = inferenceRecords(pg.db, pg.mapper, retention, pg.tx)
            val now = Instant.now()
            fun frame(index: Long, piece: Int, raw: ByteArray, complete: Boolean) = pg.mapper.createObjectNode()
                .put("event", "sse_chunk").put("service", "protocol").put("requestId", "r").put("attemptId", "a")
                .put("timestamp", now.toString()).put("eventIndex", index).put("piece", piece).put("complete", complete)
                .put("body", Base64.getEncoder().encodeToString(raw))
            val raw = "data: 多字节\r\n\r\n".toByteArray()
            val a = frame(1, 0, raw.copyOfRange(0, 7), false)
            val b = frame(1, 1, raw.copyOfRange(7, 8), false)
            // A blank CR ends the event even when the final LF arrives in a separate read.
            val c = frame(1, 2, raw.copyOfRange(8, raw.lastIndex), true)
            val trailingLf = frame(1, 3, raw.copyOfRange(raw.lastIndex, raw.size), true)
            val second = frame(2, 0, "data: [DONE]\n\n".toByteArray(), true)
            val expired = frame(3, 0, byteArrayOf(), true).put("timestamp", now.minusSeconds(10800).toString())
            assertEquals(1, data.store(listOf(a, c, second, expired)))
            fun event(page: Map<String, Any?>) = (page["events"] as List<*>).single() as ObjectNode
            assertFalse(event(data.page("r", "0", 1)).path("complete").booleanValue())
            data.store(listOf(a, b, c, trailingLf, second))
            val first = data.page("r", "0", 1)
            assertTrue(event(first).path("complete").booleanValue())
            val logText = event(first).path("logText")
            assertTrue(logText.isString)
            assertEquals(raw.decodeToString(), logText.stringValue())
            val last = data.page("r", first["nextCursor"] as String, 1)
            assertEquals(2, event(last).path("sseIndex").intValue())
            assertNull(last["nextCursor"])
            assertEquals(5, pg.db.queryForObject("SELECT count(*) FROM report_inference_frame", Int::class.java))
            val history = pg.requestHistory(Duration.ofHours(2), keywordSearch = true)
            val finish = pg.mapper.createObjectNode().put("service","gateway").put("event","gateway_request_finished")
                .put("requestId","r").put("attemptId","a").put("timestamp",now.toString()).put("api","messages")
            history.store(listOf(finish, finish))
            assertEquals(1L, history.page(1, 10, now.minusSeconds(1), now.plusSeconds(1), mapOf("keyword" to "多字节")).total)
            data.store(listOf(frame(9,0,"no-".toByteArray(),false), frame(9,2,"gap".toByteArray(),true)))
            assertEquals(0L, history.page(1,10,now.minusSeconds(1),now.plusSeconds(1),mapOf("keyword" to "no-gap")).total)
        }
    }

    @Test fun `a late Gateway attribution remains queryable for the configured body retention`() {
        PostgresFixture.open().use { pg ->
            val at = Instant.now().minus(Duration.ofDays(35))
            val retention = Duration.ofDays(45)
            val history = pg.requestHistory(retention, keywordSearch = true)
            pg.partitions(InferenceRetention(retention)).inference(Instant.now())
            val records = inferenceRecords(pg.db, pg.mapper, InferenceRetention(retention), pg.tx)
            val traces = traceService(pg.db, pg.mapper)
            val team = UUID.randomUUID()
            val user = UUID.randomUUID()
            val finish = pg.mapper.createObjectNode().put("service","gateway").put("event","gateway_request_finished")
                .put("timestamp",at.toString()).put("requestId","older").put("attemptId","final").put("api","messages")
                .put("publicModel","shared").put("teamId",team.toString()).put("userId",user.toString()).put("keyId",UUID.randomUUID().toString())
            val frame = finish.deepCopy().put("service","protocol").put("event","sse_chunk").put("eventIndex",1)
                .put("piece",0).put("complete",true).put("body",Base64.getEncoder().encodeToString("retained-fragment".toByteArray()))
            records.store(listOf(frame))
            assertThrows(ResponseStatusException::class.java) { history.finalAttempt(team, user, "older") }
            assertEquals(1, traces.store(listOf(finish)))
            history.store(listOf(finish))
            pg.partitions(InferenceRetention(retention)).requests(LocalDate.now(ZoneOffset.UTC))
            assertEquals(PortalDelivery("final", "shared", "messages"), history.finalAttempt(team, user, "older"))
            assertEquals(1L, history.page(1, 10, at.minusSeconds(1), at.plusSeconds(1), mapOf("keyword" to "retained-fragment")).total)
            assertEquals("older", traces.requestPageEvents(listOf("older")).single().path("requestId").asString())
        }
    }

    @Test fun `usage lane reconciles out of order retries once without creating a financial record`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val receiver = store(pg,traceService(pg.db,pg.mapper))
            val request = GatewayRequestId.create(reportedAt)
            val summary = pg.mapper.createObjectNode().put("schemaVersion",2).put("service","gateway")
                .put("event","gateway_request_finished").put("timestamp",reportedAt.toString()).put("api","openai-chat")
                .put("requestId",request).put("attemptId","two").put("httpStatus",200)
                .put("attemptCount",2).put("dispatched",true).put("deliveredAttemptId","two")
            fun post(source: String, data: String): Int = receiver.receive("gateway",source,"usage","a".repeat(64),
                0,(data.trimEnd()+"\n").toByteArray()).status
            fun total() = pg.db.queryForObject("SELECT usage_tokens FROM report_model_request WHERE request_id=?",Long::class.java,request)
            val original = finish(request)
            assertEquals(204,post("protocol-a",original))
            assertEquals(-1L,total())
            assertEquals(204,post("gateway",summary.toString()))
            assertEquals(-1L,total())
            // A lost metering record can never refund the Gateway's estimate as if it observed zero.
            val limits = pg.customerRateService()
            assertEquals(-1L,limits.actual(listOf(request))[request])
            val second = original.replace("\"one\"","\"two\"")
            assertEquals(204,post("protocol-b",second))
            assertEquals(24L,total())
            assertEquals(24L,limits.actual(listOf(request))[request])
            assertEquals(204,post("protocol-b",second))
            assertEquals(204,post("other-segment",second))
            assertEquals(24L,total())
            val amended = second.replace("\"outputTokens\":2","\"outputTokens\":3").replace("\"totalTokens\":12","\"totalTokens\":13")
            assertEquals(204,post("conflicting",amended))
            assertEquals(-1L,total())
            for (table in listOf("billing_request","billing_attempt","billing_wallet_entry","billing_evidence"))
                assertEquals(0L,pg.db.queryForObject("SELECT count(*) FROM $table",Long::class.java))
        }
    }

    @Test fun `replicas recover a split UTF-8 event and verify retransmission before accounting`() {
        PostgresFixture.open().use { pg ->
            val traces = traceService(pg.db, pg.mapper)
            val a = store(pg, traces)
            val b = store(pg, traces)
            val segment = "a".repeat(64)
            val data = finish("billing-1").toByteArray()
            val cut = data.indexOfFirst { it < 0 } + 1
            assertTrue(cut > 0)
            val tail = data.copyOfRange(cut, data.size)
            fun put(node: ReportIngestionFacade, offset: Int, value: ByteArray?) =
                node.receive("protocol", "pod", "billing", segment, offset.toLong(), value)
            assertEquals(404, put(b, 0, null).status)
            assertEquals(ReportReceipt(409, 0), put(a, 3, data))
            assertEquals(ReportReceipt(204, cut.toLong()), put(a, 0, data.copyOf(cut)))
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM billing_attempt", Int::class.java))
            assertEquals(ReportReceipt(200, cut.toLong()), put(b, 0, null))
            val gate = CountDownLatch(1)
            Executors.newFixedThreadPool(2).use { pool ->
                val calls = listOf(a, b).map { node -> pool.submit(Callable { gate.await(); put(node, cut, tail) }) }
                gate.countDown()
                calls.forEach { assertEquals(ReportReceipt(204, data.size.toLong()), it.get(10, TimeUnit.SECONDS)) }
            }
            assertEquals(2, pg.db.queryForObject("SELECT count(*) FROM report_batch", Int::class.java))
            val conflict = tail.copyOf().apply { this[0] = 65 }
            repeat(2) { assertEquals(ReportReceipt(409, data.size.toLong()), put(b, cut, conflict)) }
            assertEquals(1, pg.db.queryForObject("SELECT count(*) FROM report_batch CROSS JOIN jsonb_array_elements(conflicts)", Int::class.java))
            assertEquals(ReportReceipt(409, data.size.toLong(), 0, cut.toLong()), put(b, 1, data.copyOfRange(1, cut)))

            // A separate retained source can copy or contradict a terminal. The ledger identity spans all source segments.
            b.receive("gateway", "embedded", "billing", "b".repeat(64), 0, data)
            assertEquals(1, pg.db.queryForObject("SELECT count(*) FROM billing_evidence", Int::class.java))
            a.receive("protocol", "other", "billing", "c".repeat(64), 0, finish("billing-1", "upstream_error").toByteArray())
            assertEquals(2, pg.db.queryForObject("SELECT count(*) FROM billing_evidence", Int::class.java))
            assertEquals(1, pg.db.queryForObject("SELECT count(*) FROM billing_attempt", Int::class.java))
        }
    }

    @Test fun `two replicas append distinct conflict digests without changing the first observation or advancing the cursor`() {
        PostgresFixture.open().use { pg ->
            val stores = List(2) { store(pg, traceService(pg.db, pg.mapper)) }
            val original = finish("conflict-batch").toByteArray()
            val end = original.size.toLong()
            fun put(node: Int, bytes: ByteArray) = stores[node].receive("protocol", "pod", "billing", "a".repeat(64), 0, bytes)
            fun evidence() = pg.db.queryForList("""SELECT c->>'receivedSha256' AS digest,(c->>'observedAt')::timestamptz AS observed,
                (c->>'createTime')::timestamptz AS created,(c->>'lastUpdateTime')::timestamptz AS touched,(c->>'deleted')::boolean AS removed
                FROM report_batch CROSS JOIN jsonb_array_elements(conflicts) c
                WHERE start_offset=0 AND end_offset=? ORDER BY digest""", end)
            assertEquals(ReportReceipt(204, end), put(0, original))
            val changes = List(2) { i -> original.copyOf().apply { this[0] = (65 + i).toByte() } }
            val gate = CountDownLatch(1)
            Executors.newFixedThreadPool(2).use { pool ->
                val calls = changes.mapIndexed { i, data -> pool.submit(Callable { gate.await(); put(i, data) }) }
                gate.countDown()
                calls.forEach { assertEquals(ReportReceipt(409, end), it.get(10, TimeUnit.SECONDS)) }
            }
            val observed = evidence()
            assertEquals(2, observed.size)
            assertEquals(changes.map { HexFormat.of().formatHex(sha256(it)) }.toSet(), observed.map { it["digest"] }.toSet())
            observed.forEach {
                assertNotNull(it["observed"])
                assertNotNull(it["created"])
                assertEquals(it["created"], it["touched"])
                assertEquals(false, it["removed"])
            }
            changes.forEachIndexed { i, bytes -> assertEquals(ReportReceipt(409, end), put(1 - i, bytes)) }
            assertEquals(observed, evidence())
            assertEquals(ReportReceipt(204, end), put(1, original))
        }
    }

    @Test fun `a repeated receipt counts once and a different provider request is flagged`() {
        PostgresFixture.open().use { pg ->
            val events = pg.billingEvents()
            val index = LocalObservationIndex(20, 100000)
            val receipt = (pg.mapper.readTree(finish("client-request")) as ObjectNode)
                .put("providerId", "provider-a").put("providerResponseId", "resp-A").put("providerRequestId", "http-A")
            repeat(2) {
                assertTrue(events.accept(receipt))
                index.add("billing", receipt, receipt.toString().length)
            }
            assertEquals(1, pg.db.queryForObject("SELECT count(*) FROM billing_evidence", Int::class.java))
            assertEquals(1, index.summary()["confirmedAttempts"])
            val different = receipt.deepCopy().put("providerRequestId", "http-B")
            assertTrue(events.accept(different))
            index.add("billing", different, different.toString().length)
            assertEquals(1, index.summary()["conflictingAttempts"])
            assertEquals("conflicting_records", pg.db.queryForObject("SELECT usage_status FROM billing_attempt", String::class.java))
        }
    }

    @Test fun `probe confirmation rolls back with its cursor and a copied terminal cannot close a replacement lease`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val reports = store(pg, traceService(pg.db, pg.mapper))
            val token = UUID.randomUUID()
            pg.db.update("""INSERT INTO routing_channel_health(scope,reason,probe_token,lease_until)
                VALUES ('endpoint:test','PERMISSION',?,now()+interval '1 hour')""", token)
            val terminal = (pg.mapper.readTree(finish("a-probe")) as ObjectNode)
                .put("channelCompleted", true).put("channelProbeId", token.toString())
            val unsupported = terminal.deepCopy().put("event", "unknown-event").put("requestId", "z-invalid")
            val segment = "e".repeat(64)
            fun upload(source: String, vararg rows: ObjectNode): ReportReceipt {
                val bytes = rows.joinToString("\n", postfix = "\n").toByteArray()
                return reports.receive("protocol", source, "billing", segment, 0, bytes)
            }
            fun currentToken() = pg.db.queryForObject(
                "SELECT probe_token FROM routing_channel_health WHERE scope='endpoint:test'", UUID::class.java)

            val failure = assertThrows(ResponseStatusException::class.java) { upload("a", terminal, unsupported) }
            assertEquals(422, failure.statusCode.value())
            assertEquals(404, reports.receive("protocol", "a", "billing", segment, 0, null).status)
            assertEquals(token, currentToken())
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM billing_evidence", Int::class.java))

            val ack = upload("a", terminal)
            assertEquals(ReportReceipt(204, (terminal.toString() + "\n").toByteArray().size.toLong()), ack)
            assertEquals(UUID(0, 0), currentToken())
            val replacement = UUID.randomUUID()
            pg.db.update("""UPDATE routing_channel_health SET reason='PERMISSION',probe_token=?,lease_until=now()+interval '1 hour'
                WHERE scope='endpoint:test'""", replacement)
            assertEquals(ack, upload("a", terminal))
            assertEquals(204, upload("b", terminal.deepCopy().put("channelProbeId", replacement.toString())).status)
            assertEquals(replacement, currentToken())
            assertEquals(1, pg.db.queryForObject("SELECT epoch FROM routing_channel_health WHERE scope='endpoint:test'", Int::class.java))
            assertEquals(1, pg.db.queryForObject("SELECT count(*) FROM billing_evidence", Int::class.java))
        }
    }

    @Test fun `archived receipt still proves a replay and a retired source cannot resume`() {
        PostgresFixture.open().use { pg ->
            val receiver = store(pg, traceService(pg.db, pg.mapper))
            val segment = "d".repeat(64)
            val payload = finish("original").toByteArray()
            fun send(offset: Long, bytes: ByteArray?) = receiver.receive("protocol", "pod", "billing", segment, offset, bytes)
            assertEquals(ReportReceipt(204, payload.size.toLong()), send(0, payload))
            pg.db.update("UPDATE report_batch SET deleted=true")
            assertEquals(ReportReceipt(204, payload.size.toLong()), send(0, payload))
            pg.db.update("UPDATE report_source SET deleted=true")
            assertEquals(410, send(0, null).status)
            assertEquals(410, send(0, payload).status)
            assertEquals(410, send(payload.size.toLong(), finish("new").toByteArray()).status)
            assertEquals(1, pg.db.queryForObject("SELECT count(*) FROM billing_request", Int::class.java))
        }
    }

    @Test fun `failed billing batch rolls back earlier facts and cursor`() {
        PostgresFixture.open().use { pg ->
            val receiver = store(pg, traceService(pg.db, pg.mapper))
            val data = finish("a") + finish("z").replace("attempt_finished", "unsupported_kind")
            fun upload(bytes: ByteArray?) = receiver.receive("protocol", "pod", "billing", "d".repeat(64), 0, bytes)
            assertEquals(422, assertThrows(ResponseStatusException::class.java) { upload(data.toByteArray()) }.statusCode.value())
            assertEquals(404, upload(null).status)
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM billing_evidence", Int::class.java))
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM report_batch", Int::class.java))
            val corrected = finish("a").toByteArray()
            assertEquals(204, upload(corrected).status)
            assertEquals(204, receiver.receive("protocol", "copy", "billing", "f".repeat(64), 0, corrected).status)
            assertEquals(1, pg.db.queryForObject("SELECT count(*) FROM billing_evidence", Int::class.java))
        }
    }

    @Test fun `local retention excludes expired traces and drops whole partitions while receipts survive`() {
        PostgresFixture.open().use { pg ->
            val traces = traceService(pg.db, pg.mapper)
            pg.partitions().traces(LocalDate.now())
            val receiver = store(pg, traces)
            val today = LocalDate.now()
            val oldest = today.minusDays(29).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant()
            val segment = "e".repeat(64)
            fun trace(service: String, kind: String, at: Instant, fields: String): ByteArray =
                ("""{"schemaVersion":2,"service":"$service","event":"$kind","timestamp":"$at","requestId":"trace-1","attemptId":"one",$fields}""" + "\n").toByteArray()
            val edge = trace("gateway", "gateway_request_finished", oldest, """"teamId":"team-1","httpStatus":200""")
            val detail = trace("protocol", "upstream_attempt_finished", oldest.plusSeconds(1),
                """"endpointId":"endpoint-a","publicModel":"alias","httpStatus":502,"durationMs":123,
                    "payload":{"prompt":"private sentinel"},"sseDelta":"private sentinel","usage":{"vendor":"private sentinel"},
                    "reconciliation":{"cacheHitTokens":3,"outputTokens":null,"extension":"private sentinel"}""".trimIndent().lines().joinToString(""))
            val expired = trace("protocol", "protocol_request_finished", oldest.minusSeconds(1), """"httpStatus":200""")
            assertEquals(204, receiver.receive("gateway", "g", "trace", segment, 0, edge).status)
            assertEquals(204, receiver.receive("protocol", "p", "trace", segment, 0, detail + expired).status)
            assertEquals(204, receiver.receive("gateway", "embedded", "trace", segment, 0, detail).status)
            assertEquals(2, (traces.request("trace-1")["events"] as List<*>).size)
            val filtered = traces.events("team-1", "alias", "endpoint-a", 502, oldest, oldest.plusSeconds(2), 10)
            assertEquals(1, (filtered["events"] as List<*>).size)
            val audit = (filtered["events"] as List<*>).single() as ObjectNode
            assertEquals(3, audit.path("reconciliation").path("cacheHitTokens").intValue())
            assertEquals(-1, audit.at("/reconciliation/outputTokens").intValue())
            assertTrue(pg.db.queryForObject("""SELECT payload::jsonb->'reconciliation'->'outputTokens'='null'::jsonb
                FROM report_trace_event WHERE service='protocol'""", Boolean::class.java)!!)
            assertFalse(pg.db.queryForObject("SELECT payload FROM report_trace_event WHERE service='protocol'", String::class.java)!!.contains("private sentinel"))
            pg.db.update("""UPDATE report_trace_event SET payload=(payload::jsonb || '{"prompt":"private sentinel"}'::jsonb)::text WHERE service='protocol'""")
            assertFalse(filtered.toString().contains("private sentinel"))
            assertFalse(traces.request("trace-1").toString().contains("private sentinel"))
            pg.db.update("UPDATE report_trace_event SET deleted=true WHERE service='gateway'")
            assertEquals(1, (traces.request("trace-1")["events"] as List<*>).size)
            assertTrue((traces.events("team-1", null, null, null, oldest, oldest.plusSeconds(2), 10)["events"] as List<*>).isEmpty())
            assertEquals(1, pg.db.queryForObject("SELECT sum(expired_events) FROM report_batch", Int::class.java))
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM billing_evidence", Int::class.java))
            pg.partitions().traces(today.plusDays(1))
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM report_trace_event", Int::class.java))
            assertEquals(ReportReceipt(204, edge.size.toLong()), receiver.receive("gateway", "g", "trace", segment, 0, edge))
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM report_trace_event", Int::class.java))
        }
    }

    @Test fun `two receivers share stalled billing progress and an idle or replayed segment never raises an alert`() {
        PostgresFixture.open().use { pg ->
            val traces = traceService(pg.db, pg.mapper)
            val a = store(pg, traces)
            val b = store(pg, traces)
            val alerts = BillingAlertQuery(pg.db, BillingAlertSettings(Duration.ofMinutes(10), Duration.ofMinutes(2)))
            val segment = "d".repeat(64)
            val first = finish("one").toByteArray()
            val second = finish("two").toByteArray()
            val length = first.size.toLong() + second.size
            fun inspect() = alerts.snapshot(20, 0, Instant.now().plusSeconds(121)).stalledReporters
            a.receive("protocol", "idle", "billing", segment, 0, first, first.size.toLong())
            a.receive("gateway", "busy", "billing", segment, 0, null, length)
            val otherSegment = "3".repeat(64)
            val other = finish("three").toByteArray()
            b.receive("gateway", "busy", "billing", otherSegment, 0, null, other.size.toLong())
            val initial = inspect().single()
            assertEquals("busy", initial["instance"])
            assertEquals(1L, (initial["affectedReporters"] as Number).toLong())
            assertEquals(2L, (initial["stalledSegments"] as Number).toLong())
            assertEquals(length + other.size, (initial["knownPendingBytes"] as Number).toLong())
            assertTrue(alerts.snapshot(20, 0).stalledReporters.isEmpty())
            val bad = "invalid-json\n".toByteArray()
            assertThrows(ResponseStatusException::class.java) { b.receive("gateway", "busy", "billing", segment, 0, bad, length) }
            b.receive("gateway", "busy", "billing", segment, 0, null, length)
            assertEquals(initial["stalledSince"], inspect().single()["stalledSince"])
            b.receive("gateway", "busy", "billing", otherSegment, 0, other, other.size.toLong())
            a.receive("gateway", "busy", "billing", segment, 0, first, length)
            val partial = inspect().single()
            assertEquals(1L, (partial["stalledSegments"] as Number).toLong())
            assertEquals(second.size.toLong(), (partial["knownPendingBytes"] as Number).toLong())
            b.receive("gateway", "busy", "billing", segment, 0, first, length)
            assertEquals(partial["stalledSince"], inspect().single()["stalledSince"])
            b.receive("gateway", "busy", "billing", segment, first.size.toLong(), second, length)
            assertTrue(inspect().isEmpty())
            assertEquals(3, pg.db.queryForObject("SELECT count(*) FROM billing_attempt", Int::class.java))
        }
    }
    @Test fun `two Controls place concurrent and late receipts in the UTC partition of the original UUIDv7`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val day = LocalDate.now(ZoneOffset.UTC).minusDays(2)
            val issued = day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().minusMillis(1)
            val request = GatewayRequestId.create(issued)
            assertEquals(7, UUID.fromString(request).version())
            assertEquals(2, UUID.fromString(request).variant())
            assertEquals(issued, GatewayRequestId.createdAt(request))
            val replicas = List(2) { pg.requestHistory() }
            val rows = listOf(issued, issued.plusSeconds(2)).map { at -> pg.mapper.createObjectNode()
                .put("requestId",request).put("attemptId","one").put("timestamp",at.toString())
                .put("event","gateway_request_finished").put("service","gateway").put("api","chat/completions") }
            val barrier = java.util.concurrent.CyclicBarrier(2)
            Executors.newFixedThreadPool(2).use { pool ->
                val calls = replicas.mapIndexed { i, replica -> pool.submit { barrier.await(); replica.store(listOf(rows[i])) } }
                calls.forEach { it.get(10,TimeUnit.SECONDS) }
            }
            replicas.first().store(rows)
            assertEquals(listOf("report_request_d_" + day.toString().replace("-","")),
                pg.db.queryForList("SELECT tableoid::regclass::text FROM report_model_request WHERE request_id=?",String::class.java,request))
            assertEquals(issued.epochSecond/10,pg.db.queryForObject("SELECT request_bucket FROM report_model_request WHERE request_id=?",Long::class.java,request))
        }
    }
}
