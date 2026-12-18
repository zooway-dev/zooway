package org.zooway.control.billing

import org.zooway.common.observability.RuntimeEvent
import org.zooway.common.tasks.ProviderTaskTrace
import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.AccountFixture
import org.zooway.control.api.internal.tasks.MediaMeterController
import org.zooway.control.batch.mediaMetering
import org.zooway.control.billing.ledger.NativeFacts
import org.zooway.control.billing.reports.BillingReportQuery
import org.zooway.control.pricing.PricingQuery
import java.time.Instant
import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.web.MockHttpServletRequest

internal class NativeUsageTest {
    @Test
    fun `a late media create receipt binds its original unknown submission once`() {
        PostgresFixture.dml().use { pg ->
            val events = pg.billingEvents()
            val team = UUID.randomUUID()
            val request = UUID.randomUUID()
            val attempt = UUID.randomUUID()
            val start = Instant.now()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'studio')", team)
            pg.db.update("""INSERT INTO async_task_resource(id,team_id,kind,endpoint_id,public_model,purpose,created_at_ms,
                submission_request_id,submission_attempt_id,submission_api,dispatch_started_at,task_status)
                VALUES (?,?,'media','video-endpoint','video','media_task',?,?,?,'dashscope-video',now()-interval '6 minutes','acceptance_unknown')""",
                request.toString(), team, start.toEpochMilli(), request, attempt)
            val event = pg.mapper.createObjectNode().put("schemaVersion", 2).put("service","protocol").put("event","media_upstream_result")
                .put("api","dashscope-video").put("operation","create").put("reason","response").put("httpStatus",200)
                .put("teamId",team.toString()).put("requestId",request.toString()).put("attemptId",attempt.toString())
                .put("endpointId","video-endpoint").put("publicModel","video").put("nativeTaskId","provider-task")
                .put("timestamp",start.toString()).put("gatewayStartedAt",start.toString()).put("startedAt",start.toString())
            val row = "SELECT task_status FROM async_task_resource WHERE submission_request_id=?"
            val observed = RuntimeEvent("protocol", "media_create_trace", start, request.toString(), attempt.toString()).apply {
                put("teamId", team.toString())
                put("endpointId", "video-endpoint")
                put("publicModel", "video")
                put("api", "dashscope-video")
                put("providerTrace", ProviderTaskTrace("bailian-beijing", "wan", "provider-create-id", start))
            }
            // Read the same JSON produced by the Protocol's JSONL writer, including the precise attempt start.
            val trace = pg.mapper.readTree(tools.jackson.databind.json.JsonMapper.shared().writeValueAsString(observed))
            assertTrue(events.accept(trace))
            assertEquals("provider-create-id", pg.db.queryForObject(
                "SELECT submission_trace->>'providerRequestId' FROM async_task_resource WHERE submission_request_id=? AND next_recovery_at<=now()",
                String::class.java, request))
            pg.db.update("UPDATE async_task_resource SET next_recovery_at=now()+interval '5 minutes' WHERE submission_request_id=?", request)
            assertTrue(events.accept(trace))
            assertTrue(pg.db.queryForObject("SELECT next_recovery_at>now() FROM async_task_resource WHERE submission_request_id=?", Boolean::class.java, request)!!)
            val incomplete = event.deepCopy().put("reason", "incomplete")
            incomplete.remove("nativeTaskId")
            assertTrue(events.accept(incomplete))
            for (emptyId in listOf("", " \t")) {
                assertTrue(events.accept(incomplete.deepCopy().put("nativeTaskId", emptyId)))
            }
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM billing_native_usage", Int::class.java))
            assertTrue(events.accept(event.deepCopy().put("attemptId",UUID.randomUUID().toString())))
            assertEquals("acceptance_unknown", pg.db.queryForObject(row,String::class.java,request))
            repeat(2) { assertTrue(events.accept(event)) }
            assertEquals("accepted", pg.db.queryForObject(row,String::class.java,request))
            assertEquals(1, pg.db.queryForObject("SELECT count(*) FROM async_task_resource WHERE upstream_id='provider-task'",Int::class.java))
        }
    }

    @Test
    fun `late video submission supplies the missing input type and a contradicting receipt stays in review`() {
        val mapper = tools.jackson.databind.json.JsonMapper.builder().build()
        val facts = NativeFacts("job", mapper.createObjectNode(), 0, mapper.createObjectNode(), mapper.createObjectNode(), null)
        val done = mapper.createObjectNode().put("operation", "query").put("usageFinal", true)
        done.putObject("usage").put("completion_tokens", 200_000)
        facts.observe(done)
        val start = mapper.createObjectNode().put("operation", "create").put("hasInputVideo", true)
        facts.observe(start)
        facts.attachVideoInput()
        assertTrue(facts.payload.at("/usage/has_input_video").booleanValue())
        facts.observe(done)
        facts.attachVideoInput()
        assertNull(facts.conflict)
        val contrary = done.deepCopy()
        contrary.withObjectProperty("usage").put("has_input_video", false)
        facts.observe(contrary)
        assertNotNull(facts.conflict)
    }

    @Test
    fun `rechecking a synchronous image with a provider task ID still bills one attempt`() {
        PostgresFixture.dml().use { pg ->
            val at = Instant.now()
            val event = pg.mapper.createObjectNode().put("schemaVersion", 2).put("event", "media_upstream_result").put("service", "protocol")
                .put("api", "openai-images").put("operation", "create").put("publicModel", "image").put("providerId", "cloud")
                .put("endpointId", "ep").put("requestId", "image-request").put("attemptId", "image-run")
                .put("timestamp", at.toString()).put("startedAt", at.toString()).put("nativeTaskId", "extension").put("usageFinal", true)
            event.putObject("usage").put("image_count", 1).put("width", 512).put("height", 512)
            val ledger = billingLedger(pg.db, pg.tx, pg.mapper, PricingQuery(pg.db))
            val events = pg.billingEvents(ledger)
            val reports = BillingReportQuery(pg.db, pg.tx, pg.mapper)
            assertTrue(events.accept(event))
            val item = reports.nativeUsage("ep", 10, 0,from=at.minusSeconds(3600),to=at.plusSeconds(3600)).single()
            assertEquals("attempt:image-run", item["item_id"])
            ledger.recheck(item.getValue("billing_id") as String)
            assertTrue(events.accept(event))
            val replay = reports.nativeUsage("ep", 10, 0,from=at.minusSeconds(3600),to=at.plusSeconds(3600)).single()
            assertEquals(item["billing_id"], replay["billing_id"])
            assertEquals("missing_price", replay["purchase_status"])
            assertEquals("awaiting_outcome", replay["sale_status"])
        }
    }

    @Test
    fun `repeat media polls produce one item and separate realtime responses retain their own usage`() {
        val start = Instant.now().minusSeconds(3600)
        val end = start.plusSeconds(7200)
        PostgresFixture.dml().use { pg ->
            val events = pg.billingEvents()
            val reports = BillingReportQuery(pg.db, pg.tx, pg.mapper)
            val submitted = pg.mapper.createObjectNode().put("schemaVersion", 2).put("service", "protocol")
                .put("event", "media_upstream_result").put("api", "dashscope-video").put("endpointId", "bl-video")
                .put("requestId", "submitted").put("attemptId", "a").put("timestamp", Instant.now().toString())
                .put("nativeTaskId", "video-job").put("taskStatus", "PENDING").put("usageFinal", false)
            val completed = submitted.deepCopy().put("requestId", "polled").put("attemptId", "b")
                .put("taskStatus", "SUCCEEDED").put("usageFinal", true)
            completed.putObject("usage").put("duration", 8)
            assertTrue(events.accept(submitted))
            assertTrue(events.accept(submitted.deepCopy().put("taskStatus", "UNKNOWN")))
            assertEquals("unknown_delivery", reports.nativeUsage("bl-video", 10, 0,from=start,to=end).single()["sale_status"])
            for (observation in listOf(completed, completed, submitted)) assertTrue(events.accept(observation))
            assertEquals("missing_submission", reports.nativeUsage("bl-video", 10, 0,from=start,to=end).single()["status"])
            val disputed = completed.deepCopy()
            disputed.withObjectProperty("usage").put("duration", 10)
            assertTrue(events.accept(disputed))
            assertEquals("conflicting_records", reports.nativeUsage("bl-video", 10, 0,from=start,to=end).single()["status"])

            val turn = pg.mapper.createObjectNode().put("schemaVersion", 2).put("service", "protocol")
                .put("event", "realtime_response_usage").put("endpointId", "bl-audio").put("requestId", "ws")
                .put("attemptId", "socket").put("timestamp", Instant.now().toString()).put("status", "completed").put("usageFinal", true)
            turn.putObject("usage").put("audio_tokens", 16)
            for (id in listOf("r1", "r2", "r1")) assertTrue(events.accept(turn.put("upstreamResponseId", id)))
            assertEquals(2, reports.nativeUsage("bl-audio", 10, 0,from=start,to=end).size)
            assertEquals(3, pg.db.queryForObject("SELECT count(*) FROM billing_attempt", Int::class.java))
        }
    }

    @Test
    fun `only a gateway serving the original endpoint claims an open media task`() {
        PostgresFixture.dml().use { pg ->
            val team = UUID.randomUUID()
            val key = UUID.randomUUID().toString()
            val request = MockHttpServletRequest().apply { addHeader("Authorization", "Bearer $key") }
            val credentials = AccountFixture(pg.db, pg.tx).credentials(MockEnvironment().withProperty("control.accounts.service-token", key)
                .withProperty("control.accounts.admin-token", UUID.randomUUID().toString()))
            val controller = MediaMeterController(credentials, mediaMetering(pg.db, pg.tx, pg.billingEvents(), pg.mapper))
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'media')", team)
            pg.db.update("""INSERT INTO async_task_resource(id,team_id,kind,endpoint_id,public_model,upstream_id,purpose,created_at_ms,submission_api,poll_deadline,media_submission)
                VALUES ('task_1',?,'media','bl-video','video','vendor-job','media_task',0,'dashscope-video',now()+interval '2 hours',
                '{"api":"dashscope-video","requestId":"submit","attemptId":"a","gatewayStartedAt":"2026-01-01T00:00:00Z",
                  "attemptStartedAt":"2026-01-01T00:00:01Z"}'::jsonb)""", team)
            assertTrue(controller.claim(request, setOf("other")).isEmpty())
            val job = controller.claim(request, setOf("bl-video")).single()
            assertEquals(team.toString(), job.teamId())
            assertEquals("vendor-job", job.upstreamId())
            assertEquals("dashscope-video", job.submission().api())
            assertTrue(controller.claim(request, setOf("bl-video")).isEmpty())
            pg.db.update("UPDATE async_task_resource SET next_poll_at=now() WHERE id=?", job.id())
            assertEquals(job, controller.claim(request, setOf("bl-video")).single())
            val event = pg.mapper.createObjectNode().put("schemaVersion", 2).put("event", "media_upstream_result")
                .put("service", "protocol").put("operation", "query").put("requestId", "poll").put("attemptId", "poll-attempt")
                .put("timestamp", Instant.now().toString()).put("nativeTaskId", job.upstreamId()).put("endpointId", job.endpointId())
                .put("publicModel", job.publicModel()).put("teamId", team.toString()).put("taskStatus", "SUCCEEDED").put("usageFinal", true).put("api","dashscope-video")
            event.putObject("usage").put("duration", 3)
            controller.complete(request, job.id(), event)
            controller.complete(request, job.id(), event)
            assertEquals(1, pg.db.queryForObject("SELECT count(*) FROM billing_native_usage", Int::class.java))
            pg.db.update("UPDATE async_task_resource SET next_poll_at=now()")
            assertTrue(controller.claim(request, setOf("bl-video")).isEmpty())
        }
    }
}
