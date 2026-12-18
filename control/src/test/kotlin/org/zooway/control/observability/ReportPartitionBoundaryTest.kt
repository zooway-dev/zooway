package org.zooway.control.observability

import org.zooway.common.observability.GatewayRequestId
import org.zooway.control.PostgresFixture
import org.zooway.control.api.internal.observability.LogReportController
import org.zooway.control.config.DeploymentTime
import org.zooway.control.config.InferenceRetention
import org.zooway.control.config.ReportReceiverSettings
import org.zooway.control.observability.external.ExternalObservability
import org.zooway.control.observability.fixture.RequestHistoryFixture
import org.zooway.control.observability.fixture.inferenceRecords
import org.zooway.control.observability.fixture.reportIngestion
import org.zooway.control.observability.fixture.requestArchives
import org.zooway.control.observability.fixture.traceService
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.mock.env.MockEnvironment
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import tools.jackson.databind.node.ObjectNode

internal class ReportPartitionBoundaryTest {
    private val token = UUID.randomUUID().toString()

    private fun trace(pg: PostgresFixture, kind: String, id: String, at: Instant): ObjectNode =
        pg.mapper.createObjectNode().put("schemaVersion", 2).put("service", "gateway").put("event", kind)
            .put("requestId", id).put("attemptId", "one").put("api", "openai-chat").put("timestamp", at.toString())

    private fun reports(pg: PostgresFixture, requestTime: Instant, eventTime: Instant, now: Instant): List<ObjectNode> {
        val id = GatewayRequestId.create(requestTime)
        return listOf(
            trace(pg, "gateway_request_finished", id, now),
            trace(pg, "gateway_route_selected", id, eventTime),
            trace(pg, "chat_requesting", id, eventTime).put("eventIndex", 0).put("piece", 0).put("complete", true).put("body", "YQ=="),
        )
    }

    private fun upload(mvc: MockMvc, source: String, event: ObjectNode, expectedStatus: Int) {
        val kind = event.path("event").asString()
        val stream = if (kind == "chat_requesting") "inference" else "trace"
        val body = (event.toString() + "\n").toByteArray()
        val path = "/internal/observability/logs/gateway/$source-$kind/$stream/" + "a".repeat(64)
        val response = mvc.perform(put(path).header("Authorization", "Bearer $token").header("Upload-Offset", "0")
            .contentType(MediaType.APPLICATION_OCTET_STREAM).content(body)).andReturn().response
        assertEquals(expectedStatus, response.status, "$source $kind")
        if (expectedStatus == 204) assertEquals(body.size.toString(), response.getHeader("Upload-Offset"))
    }

    @Test fun `yesterdays scheduled maintenance covers the full reporting window after midnight`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val retention = InferenceRetention(Duration.ofDays(3))
            val traces = traceService(pg.db, pg.mapper)
            val requests = RequestHistoryFixture(pg.db, retention, pg.tx, ExternalObservability(MockEnvironment(), pg.mapper, retention))
            val partitions = pg.partitions(retention)
            val store = reportIngestion(pg.db, pg.tx, pg.mapper, traces, { error("Unexpected billing event") },
                inferenceRecords(pg.db, pg.mapper, retention, pg.tx), requests, requestArchives(pg.db, retention, pg.tx))
            val mvc = MockMvcBuilders.standaloneSetup(LogReportController(ReportReceiverSettings(token), store)).build()
            val now = Instant.now()
            val zone = DeploymentTime.zone
            val today = now.atZone(zone).toLocalDate()
            val utcToday = now.atZone(ZoneOffset.UTC).toLocalDate()
            fun maintain(local: LocalDate, utc: LocalDate) {
                partitions.traces(local)
                partitions.inference(local.atStartOfDay(zone).toInstant())
                partitions.requests(utc)
            }
            maintain(today.minusDays(1), utcToday.minusDays(1))
            val midnight = today.atStartOfDay(zone).toInstant()
            val requestMidnight = utcToday.atStartOfDay(ZoneOffset.UTC).toInstant()
            val end = today.plusDays(3).atStartOfDay(zone).toInstant()
            val requestEnd = utcToday.plusDays(3).atStartOfDay(ZoneOffset.UTC).toInstant()
            val batches = listOf(
                reports(pg, requestMidnight.minusMillis(1), midnight.minusMillis(1), now),
                reports(pg, requestMidnight, midnight, now),
                reports(pg, requestEnd.minusMillis(1), end.minusMillis(1), now),
            )
            for ((index, events) in batches.withIndex()) {
                for (event in events) {
                    upload(mvc, "node-$index", event, 204)
                    upload(mvc, "node-$index", event, 204)
                    upload(mvc, "copy-$index", event, 204)
                }
            }
            maintain(today, utcToday)
            // Even with the extra physical partition present, the first instant of T+3 must be rejected.
            for (event in reports(pg, requestEnd, end, now)) upload(mvc, "outside", event, 422)
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM report_source WHERE instance LIKE 'outside-%'", Int::class.java))
            assertEquals(3, pg.db.queryForObject("SELECT count(*) FROM report_model_request", Int::class.java))
            assertEquals(6, pg.db.queryForObject("SELECT count(*) FROM report_trace_event", Int::class.java))
            assertEquals(3, pg.db.queryForObject("SELECT count(*) FROM report_inference_piece", Int::class.java))
        }
    }

    @Test fun `a trace child created before the V1 indexes inherits lookup indexes and enforces replay identity`() {
        val at = Instant.now()
        val day = at.atZone(ZoneOffset.UTC).toLocalDate()
        PostgresFixture.open { pg ->
            val ddl = requireNotNull(javaClass.getResource("/db/postgresql/V1__init.sql")).readText()
            val partitionClause = "PARTITION BY RANGE (event_day);"
            val table = ddl.indexOf("CREATE TABLE report_trace_event (")
            val clause = ddl.indexOf(partitionClause, table)
            require(table >= 0 && clause > table)
            val afterCreate = clause + partitionClause.length
            pg.tx.executeWithoutResult {
                pg.db.execute(ddl.substring(0, afterCreate))
                pg.db.execute("CREATE TABLE early_trace PARTITION OF report_trace_event FOR VALUES FROM ('$day') TO ('${day.plusDays(1)}')")
                pg.db.execute(ddl.substring(afterCreate))
            }
        }.retainingOnFailure { pg ->
            val inherited = pg.db.queryForList("""SELECT p.indexrelid::regclass::text
                FROM pg_index p JOIN pg_inherits i ON i.inhparent=p.indexrelid JOIN pg_index c ON c.indexrelid=i.inhrelid
                WHERE p.indrelid='report_trace_event'::regclass AND c.indrelid='early_trace'::regclass
                  AND p.indisvalid AND c.indisvalid AND c.indisready""", String::class.java)
            assertEquals(setOf("report_trace_event_pkey", "report_trace_endpoint", "report_trace_model", "report_trace_request",
                "report_trace_status", "report_trace_team", "report_trace_time"), inherited.toSet())
            val traces = traceService(pg.db, pg.mapper)
            val event = trace(pg, "gateway_route_selected", GatewayRequestId.create(at), at)
            traces.store(listOf(event))
            traces.store(listOf(event))
            assertEquals(1, pg.db.queryForObject("SELECT count(*) FROM early_trace", Int::class.java))
        }
    }
}
