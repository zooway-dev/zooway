package org.zooway.control.observability

import org.zooway.common.observability.GatewayRequestId
import org.zooway.common.observability.evidence.InferenceBodyGzip
import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.AccountFixture
import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.accounts.auth.SessionQuery
import org.zooway.control.accounts.credentialDigest
import org.zooway.control.api.portal.observability.TeamArchiveController
import org.zooway.control.billing.reports.BillingReportQuery
import org.zooway.control.config.DeploymentTime
import org.zooway.control.config.InferenceRetention
import org.zooway.control.config.SystemConfigRepo
import org.zooway.control.observability.archive.model.ArchiveScope
import org.zooway.control.observability.fixture.RequestHistoryFixture
import org.zooway.control.observability.fixture.inferenceRecords
import org.zooway.control.observability.fixture.reportIngestion
import org.zooway.control.observability.fixture.requestArchives
import org.zooway.control.observability.fixture.traceService
import org.zooway.control.observability.ingest.ReportIngestionFacade
import org.zooway.control.observability.ingest.ReportReceipt
import org.zooway.control.observability.traffic.CustomerRateHistoryQuery
import jakarta.servlet.http.HttpServletRequest
import java.io.ByteArrayOutputStream
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset.UTC
import java.util.Base64
import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.server.ResponseStatusException

internal class InferenceCaptureTest {
    private val off = InferenceRetention(Duration.ofDays(1), capture = "none", requestHistoryRetention = Duration.ofDays(1))

    @Test fun `non-model HTTP route survives the trace projection without exposing audit fields to portal readers`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val team = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'File owner')", team)
            val key = pg.apiKey(team)
            val user = pg.db.queryForObject("SELECT user_id FROM account_api_key WHERE id=?", UUID::class.java, key)!!
            pg.db.update("UPDATE account_user SET show_inference_logs=true WHERE id=?", user)
            val at = Instant.now()
            val request = GatewayRequestId.create(at)
            val retention = InferenceRetention(Duration.ofDays(1))
            pg.partitions(retention).inference(at)
            pg.partitions(retention).traces(at.atZone(UTC).toLocalDate())
            val history = pg.requestHistory(retention.retention)
            val records = inferenceRecords(pg.db, pg.mapper, retention, pg.tx)
            val traces = traceService(pg.db, pg.mapper)
            val finish = pg.mapper.createObjectNode().put("timestamp", at.toString()).put("requestId", request)
                .put("attemptId", "last").put("api", "files").put("service", "gateway").put("event", "gateway_request_finished")
                .put("teamId", team.toString()).put("userId", user.toString()).put("keyId", key.toString())
                .put("httpMethod", "POST").put("requestPath", "/v1/files").put("endpointId", "operator-only")
            val started = finish.deepCopy().put("event", "gateway_request_started")
            assertFalse(auditMetadata(started.deepCopy().put("requestPath", "/v1/files?key=hidden")).has("requestPath"))
            assertFalse(auditMetadata(finish.deepCopy().put("requestPath", "/" + "x".repeat(256))).has("requestPath"))
            val outcome = finish.deepCopy().put("dispatched", false).put("delivery", "undelivered")
            assertEquals(false, auditMetadata(outcome).path("dispatched").booleanValue())
            assertEquals("undelivered", auditMetadata(outcome).path("delivery").asString())
            assertFalse(auditMetadata(outcome.deepCopy().put("service", "protocol")).has("delivery"))
            assertFalse(auditMetadata(outcome.deepCopy().put("delivery", "untrusted")).has("delivery"))
            assertFalse(auditMetadata(outcome.deepCopy().put("dispatched", "true")).has("dispatched"))
            traces.store(listOf(started, finish))
            history.store(listOf(finish))
            records.store(listOf(finish.deepCopy().put("event", "chat_requesting").put("eventIndex", 0)
                .put("piece", 0).put("complete", true).put("body", "e30=")))
            val reads = history.queries(traces, records)
            val admin = reads.requests(1, 10, at.minusSeconds(5), at.plusSeconds(5), true, emptyMap()) {}
            val events = requireNotNull(admin.events)
            assertEquals(2, events.size)
            assertTrue(events.all { it.path("requestPath").asString() == "/v1/files" && it.path("httpMethod").asString() == "POST" })
            val page = reads.ownRequests(user, team, 1, 10, at.minusSeconds(5), at.plusSeconds(5)) {}
            val detail = reads.ownRequest(user, team, request, "0", 10)
            for (row in listOf(page.items.single(), detail)) {
                assertEquals("files", row["api"])
                assertEquals("POST", row["httpMethod"])
                assertEquals("/v1/files", row["requestPath"])
                assertFalse("operator-only" in row.toString())
            }
            assertThrows(ResponseStatusException::class.java) { reads.ownRequest(user, UUID.randomUUID(), request, "0", 10) }
        }
    }

    @Test fun `portal filters are applied to the original member and key before retention count and pagination`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val team = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'Filter owner')", team)
            val key = pg.apiKey(team)
            val peerKey = pg.apiKey(team)
            fun owner(id: UUID) = pg.db.queryForObject("SELECT user_id FROM account_api_key WHERE id=?", UUID::class.java, id)!!
            val user = owner(key)
            pg.db.update("UPDATE account_user SET show_inference_logs=true,last_update_time=clock_timestamp() WHERE id=?", user)
            val at = Instant.now()
            val retention = InferenceRetention(Duration.ofDays(1))
            pg.partitions(retention).inference(at)
            val history = pg.requestHistory(retention.retention)
            val records = inferenceRecords(pg.db, pg.mapper, retention, pg.tx)
            val reads = history.queries(traceService(pg.db, pg.mapper), records)
            var sequence = 0L
            fun log(status: Int?, model: String = "public/text", id: UUID = key, member: UUID = user, body: Boolean = true): String {
                val requestId = GatewayRequestId.create(at)
                val event = pg.mapper.createObjectNode().put("timestamp", at.plusMillis(sequence++).toString())
                    .put("requestId", requestId).put("attemptId", "last").put("event", "gateway_request_finished")
                    .put("teamId", team.toString()).put("userId", member.toString()).put("keyId", id.toString())
                    .put("api", "chat/completions").put("service", "gateway").put("publicModel", model)
                if (status != null) event.put("httpStatus", status)
                history.store(listOf(event))
                if (body) records.store(listOf(event.deepCopy().put("event", "chat_requesting").put("eventIndex", 0)
                    .put("piece", 0).put("complete", true).put("body", "e30=")))
                return requestId
            }
            val first = log(200)
            val next = log(302)
            val error = log(400)
            val unknown = log(null)
            log(200, "public/text-extra")
            log(200, id = UUID.randomUUID())
            log(200, id = peerKey, member = owner(peerKey))
            log(200, body = false)
            pg.db.update("UPDATE account_api_key SET deleted=true,last_update_time=clock_timestamp() WHERE id=?", key)
            fun page(number: Int, outcome: String, selected: UUID = key, scope: UUID = team) =
                reads.ownRequests(user, scope, number, 1, at.minusSeconds(5), at.plusSeconds(5), "public/text", selected, outcome) {}
            for ((index, expected) in listOf(next, first).withIndex()) {
                val filtered = page(index + 1, "ok")
                assertEquals(2L, filtered.total)
                assertEquals(expected, filtered.items.single()["requestId"])
            }
            assertTrue(page(3, "ok").items.isEmpty())
            assertEquals(error, page(1, "error").items.single()["requestId"])
            assertEquals(unknown, page(1, "unknown").items.single()["requestId"])
            assertEquals(0L, page(1, "ok", peerKey).total)
            assertEquals(400, assertThrows(ResponseStatusException::class.java) { page(1, "anything") }.statusCode.value())
            assertEquals(404, assertThrows(ResponseStatusException::class.java) { page(1, "ok", scope = UUID.randomUUID()) }.statusCode.value())
            pg.db.update("UPDATE account_user SET show_inference_logs=false,last_update_time=clock_timestamp() WHERE id=?", user)
            assertEquals(404, assertThrows(ResponseStatusException::class.java) { page(1, "ok") }.statusCode.value())
        }
    }

    @Test fun `disable after authentication hides retained request bodies and prevents archive downloads`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val team = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'Archive owner')", team)
            val key = pg.apiKey(team)
            val user = pg.db.queryForObject("SELECT user_id FROM account_api_key WHERE id=?", UUID::class.java, key)!!
            pg.db.update("UPDATE account_user SET show_inference_logs=true WHERE id=?", user)
            val token = "lgs_" + UUID.randomUUID()
            pg.db.update("INSERT INTO account_session(digest,user_id,expires_at) VALUES (?,?,now()+interval '1 hour')",
                credentialDigest(token), user)
            val started = Instant.now()
            val requestId = GatewayRequestId.create(started)
            val archiveId = UUID.randomUUID()
            val retention = InferenceRetention(Duration.ofDays(1))
            pg.partitions(retention).archives(started)
            pg.partitions(retention).inference(started)
            val history = pg.requestHistory(retention.retention)
            val records = inferenceRecords(pg.db, pg.mapper, retention, pg.tx)
            val archives = requestArchives(pg.db, retention, pg.tx)
            val base = pg.mapper.createObjectNode().put("timestamp", started.toString()).put("requestId", requestId)
                .put("attemptId", "attempt").put("api", "async-image").put("service", "gateway")
                .put("teamId", team.toString()).put("userId", user.toString()).put("keyId", key.toString())
            history.store(listOf(base.deepCopy().put("event", "gateway_request_finished").put("httpStatus", 200)))
            val frame = base.deepCopy().put("event", "chat_requesting").put("eventIndex", 0)
                .put("piece", 0).put("complete", true).put("body", "cHJpdmF0ZQ==")
            records.store(listOf(frame))
            archives.store(listOf(frame.deepCopy().put("event", "archive_piece").put("kind", "media_response")
                .put("archiveId", archiveId.toString())))
            val reads = history.queries(traceService(pg.db, pg.mapper), records)

            var disableAfterLoginCheck = false
            val env = MockEnvironment().withProperty("control.accounts.admin-token", UUID.randomUUID().toString())
                .withProperty("control.accounts.service-token", UUID.randomUUID().toString())
            val fixture = AccountFixture(pg.db, pg.tx)
            val auth = object : AccountCredentialsService(env, SessionQuery(pg.db), fixture.sessionManager, fixture.passwords, SystemConfigRepo(pg.db)) {
                override fun user(request: HttpServletRequest): UUID {
                    val authenticated = super.user(request)
                    if (disableAfterLoginCheck) pg.db.update("UPDATE account_user SET status='disabled' WHERE id=?", authenticated)
                    return authenticated
                }
            }
            val controller = TeamArchiveController(archives, auth, BillingReportQuery(pg.db, pg.tx, pg.mapper), history.reader)
            val request = MockHttpServletRequest().apply { addHeader("Authorization", "Bearer $token") }
            fun list() = reads.ownRequests(user, team, 1, 10, started.minusSeconds(60), started.plusSeconds(60)) {
                auth.user(request)
            }
            assertEquals(requestId, list().items.single()["requestId"])
            val bytes = ByteArrayOutputStream()
            controller.ownContent(request, team, archiveId).body!!.writeTo(bytes)
            assertArrayEquals("private".toByteArray(), bytes.toByteArray())
            disableAfterLoginCheck = true
            val rejected = assertThrows(ResponseStatusException::class.java) { controller.ownContent(request, team, archiveId) }
            assertEquals(404, rejected.statusCode.value())
            assertEquals(404, assertThrows(ResponseStatusException::class.java) { list() }.statusCode.value())
            assertEquals(404, assertThrows(ResponseStatusException::class.java) {
                reads.ownRequest(user, team, requestId, "0", 10)
            }.statusCode.value())
        }
    }

    @Test fun `errors-only keeps error archives once and isolates raw vendor frames from the portal`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val retention = InferenceRetention(Duration.ofDays(1), capture = "errors-only")
            val now = Instant.now()
            val partitions = pg.partitions(retention)
            partitions.archives(now)
            partitions.inference(now)
            val archives = requestArchives(pg.db, retention, pg.tx)
            val owner = ArchiveScope(UUID.randomUUID(), UUID.randomUUID())
            val key = UUID.randomUUID()
            val request = GatewayRequestId.create(now)
            fun bad(kind: String, service: String, api: String) = pg.mapper.createObjectNode()
                .put("event", "archive_piece").put("service", service).put("kind", kind).put("api", api)
                .put("timestamp", now.toString()).put("requestId", request).put("attemptId", "a")
                .put("teamId", owner.team.toString()).put("userId", owner.user.toString()).put("keyId", key.toString())
                .put("archiveId", UUID.randomUUID().toString()).put("piece", 0).put("complete", true).put("body", "ZXJyb3I=")
            val input = bad("realtime_error_input", "protocol", "dashscope-realtime").put("frame", 0)
            val vendor = bad("realtime_error_output", "protocol", "dashscope-realtime").put("frame", 1)
            val media = bad("media_response", "gateway", "async-image")
            val batch = bad("batch_response", "gateway", "batches")
            repeat(2) { archives.store(listOf(input, vendor, media, batch)) }
            fun visible(scope: ArchiveScope?) = archives.list(scope, request, null, "0", 10).map { it.kind }.toSet()
            assertEquals(setOf("realtime_error_input", "media_response", "batch_response"), visible(owner))
            assertEquals(visible(owner) + "realtime_error_output", visible(null))
            val other = UUID.randomUUID()
            assertTrue(archives.list(null, request, null, "0", 10, teamId = other).isEmpty())
            assertTrue(archives.list(owner, request, key, "0", 10, teamId = other).isEmpty())
            val first = archives.list(null, request, key, "0", 1, teamId = owner.team).single()
            val rest = archives.list(null, request, key, first.cursor, 10, teamId = owner.team)
            assertEquals(3, rest.size)
            assertEquals(visible(null), (rest + first).map { it.kind }.toSet())
            assertEquals(visible(owner), archives.list(owner, request, key, "0", 10, teamId = owner.team).map { it.kind }.toSet())
            assertEquals(emptySet<String>(), visible(owner.copy(user = UUID.randomUUID())))
            val vendorId = UUID.fromString(vendor.path("archiveId").asString())
            assertTrue(archives.list(owner, request, null, "0", 10, vendorId).isEmpty())
            val page = inferenceRecords(pg.db, pg.mapper, retention, pg.tx).page(request, "0", 10)
            assertEquals("INFERENCE_ERRORS_ONLY", page["code"])
        }
    }

    @Test fun `gzip physical offset replays once and rejected encodings preserve the accepted cursor`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val now = Instant.now()
            val settings = InferenceRetention(Duration.ofDays(1))
            pg.partitions(settings).inference(now)
            val inference = inferenceRecords(pg.db,pg.mapper,settings,pg.tx)
            val sink = reportIngestion(pg.db,pg.tx,pg.mapper,traceService(pg.db,pg.mapper),
                { error("unexpected billing") },inference,pg.requestHistory(settings.retention),requestArchives(pg.db,settings,pg.tx))
            val raw = ByteArray(InferenceBodyGzip.PIECE_BYTES) { (it % 129).toByte() }
            val encoded = Base64.getEncoder().encodeToString(InferenceBodyGzip.encode(raw))
            val id = GatewayRequestId.create(now)
            val row = pg.mapper.createObjectNode().put("schemaVersion",2).put("service","gateway").put("event","chat_requesting")
                .put("requestId",id).put("attemptId","first").put("timestamp",now.toString()).put("eventIndex",0)
                .put("piece",0).put("complete",true).put("body",encoded).put("bodyEncoding","gzip")
            val line = (row.toString()+"\n").toByteArray()
            val segment = "d".repeat(64)
            fun push(offset: Int, bytes: ByteArray) = sink.receive("gateway","gzip","inference",segment,offset.toLong(),bytes)
            val split = line.size / 2
            assertEquals(split.toLong(), push(0,line.copyOfRange(0,split)).offset)
            val tail = line.copyOfRange(split,line.size)
            repeat(2) { assertEquals(ReportReceipt(204,line.size.toLong()),push(split,tail)) }
            assertArrayEquals(raw,pg.db.queryForObject("SELECT body FROM report_inference_frame WHERE request_id=?",ByteArray::class.java,id))
            for ((encoding,body) in listOf("unknown" to encoded, "gzip" to "AQID",
                "gzip" to Base64.getEncoder().encodeToString(InferenceBodyGzip.encode(raw.copyOf(raw.size+1))))) {
                row.put("eventIndex",1).put("body",body).put("bodyEncoding",encoding)
                val failure = assertThrows(ResponseStatusException::class.java) { push(line.size,(row.toString()+"\n").toByteArray()) }
                assertEquals(422,failure.statusCode.value())
            }
            assertEquals(line.size.toLong(),pg.db.queryForObject("SELECT confirmed_offset FROM report_source WHERE segment=?",Long::class.java,segment))
            assertEquals(1,pg.db.queryForObject("SELECT count(*) FROM report_inference_frame WHERE request_id=?",Int::class.java,id))
        }
    }

    @Test fun `disabled old sender can advance its cursor without storing even a partial prompt and reenable starts on a fresh line`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val now = Instant.now()
            pg.partitions(off).inference(now)
            fun receiver(settings: InferenceRetention): ReportIngestionFacade {
                val inference = inferenceRecords(pg.db, pg.mapper, settings, pg.tx)
                val archives = requestArchives(pg.db, settings, pg.tx)
                return reportIngestion(pg.db, pg.tx, pg.mapper, traceService(pg.db, pg.mapper),
                    { error("unexpected billing event") }, inference, RequestHistoryFixture(pg.db, settings, pg.tx), archives)
            }
            val on = receiver(InferenceRetention(Duration.ofDays(1)))
            val disabled = receiver(off)
            val segment = "d".repeat(64)
            val id = GatewayRequestId.create(now)
            val early = """{"incomplete":"a private prompt """.toByteArray()
            val secret = "which cannot be stored".toByteArray()
            fun put(to: ReportIngestionFacade, offset: Int, bytes: ByteArray) {
                assertEquals(ReportReceipt(204,(offset+bytes.size).toLong()),
                    to.receive("gateway","agent","inference",segment,offset.toLong(),bytes))
            }
            put(on,0,early)
            put(disabled,early.size,secret)
            put(disabled,early.size,secret)
            assertArrayEquals(byteArrayOf(0), pg.db.queryForObject("SELECT pending_line FROM report_source",ByteArray::class.java))
            val valid = pg.mapper.createObjectNode().put("schemaVersion",2).put("service","protocol").put("event","sse_chunk")
                .put("requestId",id).put("attemptId","a").put("timestamp",now.toString()).put("eventIndex",2)
                .put("piece",0).put("complete",true).put("body","cHVibGlj")
            val after = ("end of discarded frame\n" + pg.mapper.writeValueAsString(valid) + "\n").toByteArray()
            put(on,early.size+secret.size,after)
            assertEquals(1,pg.db.queryForObject("SELECT count(*) FROM report_inference_frame",Int::class.java))
            val hidden = inferenceRecords(pg.db,pg.mapper,off,pg.tx).page(id,"0",20)
            assertEquals("INFERENCE_CAPTURE_DISABLED",hidden["code"])
            assertEquals(emptyList<Any>(),hidden["events"])
        }
    }

    @Test fun `one day summary expires while key history survives for three local days and late receipts remain idempotent`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val team = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'short-history')", team)
            val key = pg.apiKey(team)
            val user = pg.db.queryForObject("SELECT user_id FROM account_api_key WHERE id=?",UUID::class.java,key)!!
            val now = Instant.now()
            val today = now.atZone(UTC).toLocalDate()
            val start = today.minusDays(1).atStartOfDay(UTC).toInstant().minusSeconds(10)
            val bucket = start.epochSecond/10
            val reports = pg.requestHistory()
            val maintenance = pg.partitions(off)
            maintenance.customerRates(now.atZone(DeploymentTime.zone).toLocalDate())
            fun finished(id: String, status: Int) = pg.mapper.createObjectNode().put("event","gateway_request_finished")
                .put("service","gateway").put("timestamp",start.toString()).put("requestId",id).put("attemptId","a")
                .put("teamId",team.toString()).put("userId",user.toString()).put("keyId",key.toString()).put("api","messages").put("httpStatus",status)
            val a = finished(GatewayRequestId.create(start),200)
            // A long request starting on the expiring day can finish inside the portal's trailing 24 hours.
            val completed = now.minusSeconds(20).truncatedTo(java.time.temporal.ChronoUnit.MICROS)
            val b = finished(GatewayRequestId.create(start),429).put("timestamp", completed.toString())
            val keys = AccountFixture(pg.db, pg.tx).portalKeys
            fun calls24h() = keys.list(user,team,"own").single()["requests24h"]
            val history = CustomerRateHistoryQuery(pg.db)
            fun count() = history.points(bucket,bucket+1,key).single().let { listOf(it.requests,it.responses429,it.pendingTokenItems) }
            reports.store(listOf(a,b))
            assertEquals(listOf(2L,1L,1L),count())
            assertEquals(1L,calls24h())
            maintenance.requests(today,now)
            maintenance.requests(today,now)
            assertEquals(0,pg.db.queryForObject("SELECT count(*) FROM report_model_request",Int::class.java))
            assertEquals(completed,pg.db.queryForObject("SELECT last_request_at FROM account_api_key WHERE id=?",Timestamp::class.java,key)!!.toInstant())
            assertEquals(1L,calls24h())
            assertEquals(listOf(2L,1L,1L),count())
            val short = RequestHistoryFixture(pg.db,off,pg.tx)
            val c = finished(GatewayRequestId.create(start),429)
            repeat(2) { short.store(listOf(a,b,c)) }
            assertEquals(listOf(3L,2L,1L),count())
            assertTrue(bucket in history.exportWindows(history.oldest(now),now.epochSecond/10,now.epochSecond/10+1,Instant.now().plusSeconds(1)))
            val requestId = a.path("requestId")
            assertTrue(requestId.isString)
            pg.db.update("""INSERT INTO billing_request(ledger_week,request_id,first_seen_at,accepted_at,key_id)
                VALUES (?,?,?,?,?)""",start.atZone(UTC).toLocalDate().with(java.time.DayOfWeek.MONDAY),requestId.stringValue(),
                Timestamp.from(start),Timestamp.from(start),key)
            // The late bill is now the single pending item. It no longer counts as a missing bill as well.
            assertEquals(listOf(3L,2L,1L),count())
        }
    }
}
