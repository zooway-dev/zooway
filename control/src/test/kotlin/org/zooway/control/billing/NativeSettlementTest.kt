package org.zooway.control.billing

import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.AccountFixture
import org.zooway.control.accounts.CatalogTokens
import org.zooway.control.api.admin.catalog.CatalogAdminController
import org.zooway.control.api.internal.tasks.MediaMeterController
import org.zooway.control.asTestOperator
import org.zooway.control.batch.mediaMetering
import org.zooway.control.billing.ledger.walletHold
import org.zooway.control.billing.reports.BillingReportQuery
import org.zooway.control.catalog.*
import org.zooway.control.catalog.CatalogAdministration
import org.zooway.control.pricing.*
import org.zooway.control.pricing.PricingQuery
import java.math.BigDecimal
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

internal class NativeSettlementTest {
    internal class Account(val pg: PostgresFixture, val api: String, rates: Map<String, String>) {
        val team = UUID.randomUUID()
        val ledger = billingLedger(pg.db, pg.tx, pg.mapper, PricingQuery(pg.db))
        val events = pg.billingEvents(ledger)
        val reports = BillingReportQuery(pg.db, pg.tx, pg.mapper)
        val prices = pricingAdmin(pg.db, pg.tx)
        val at: Instant

        init {
            val token = UUID.randomUUID().toString()
            val admin = MockHttpServletRequest().asTestOperator().apply { addHeader("Authorization", "Bearer $token") }
            val catalog = CatalogAdminController(CatalogTokens(token, null), CatalogAdministration(CatalogDatabase(pg.db, pg.tx)))
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'studio')", team)
            catalog.vendor(admin, "maker", CatalogParty("Maker"))
            catalog.provider(admin, "cloud", CatalogParty("Cloud"))
            catalog.model(admin, "native", CatalogModel("maker", "Native model", "multimodal"))
            catalog.endpoint(admin, "ep", CatalogEndpoint("cloud", "native", setOf(api)))
            pg.db.update("UPDATE catalog_endpoint SET validation_status='passed',approved_protocols=protocols WHERE id='ep'")
            catalog.publication(admin, "public", CatalogPublication("native", listOf(PublishedEndpoint("ep"))))
            prices.card("buy", CardVersion("CNY", Rates(native = rates.mapValues { it.value.toBigDecimal() })))
            prices.endpoint("ep", "PURCHASE", EndpointVersion(cardId = "buy"))
            prices.endpoint("ep", "SALE", EndpointVersion("COST_PLUS", currency = "CNY", multiplier = "2".toBigDecimal()))
            prices.group("A", GroupVersion(".4".toBigDecimal()))
            prices.team(team, TeamVersion("A"))
            prices.policy("public", PolicyVersion(listOf(QuoteRule("default", "ENDPOINT_LIST"))))
            // Gateway stores the actual media submission start at millisecond precision, after the test price publication.
            at = pg.db.queryForObject("SELECT date_trunc('milliseconds',clock_timestamp()) + interval '1 millisecond'", Timestamp::class.java)!!.toInstant()
        }

        fun event(kind: String, request: String, attempt: String): ObjectNode = pg.mapper.createObjectNode()
            .put("schemaVersion", 2).put("event", kind).put("service", if (kind == "native_delivery") "gateway" else "protocol")
            .put("requestId", request).put("attemptId", attempt).put("teamId", team.toString()).put("publicModel", "public")
            .put("endpointId", "ep").put("providerId", "cloud").put("api", api).put("startedAt", at.toString())
            .put("timestamp", at.plusSeconds(60).toString())

        fun row() = reports.nativeUsage("ep", 10, 0,from=at.minusSeconds(10),to=at.plusSeconds(3600)).single()
        fun teamRows(): JsonNode = pg.mapper.valueToTree(reports.teamRequests(team, at.minusSeconds(10), at.plusSeconds(3600), 20, 0))
    }

    @Test
    fun `a refused native call can be reported after Control closed its empty reservation`() {
        PostgresFixture.dml().use { pg ->
            val a = Account(pg, "openai-embeddings", mapOf("inferenceCall" to "1"))
            val wallets = WalletFixture(pg.db, pg.tx, PricingQuery(pg.db))
            wallets.funding.configure(a.team, "PREPAID", "CNY")
            val request = UUID.randomUUID().toString()
            wallets.admission.releaseUndispatched(a.team, request)
            val hold = requireNotNull(pg.db.walletHold(request))
            assertNull(hold.api)
            val delivery = a.event("native_delivery", request, UUID.randomUUID().toString())
                .put("dispatched", false).put("delivery", "undelivered")
            repeat(2) { assertTrue(a.events.accept(delivery)) }
            assertEquals("not_billable", a.row()["sale_status"])
            assertEquals("released", pg.db.walletHold(request)?.state)
        }
    }

    @Test
    fun `different poll requests and concurrent Control receipts settle one fractional video at submission rates`() {
        PostgresFixture.dml().use { pg ->
            val a = Account(pg, "dashscope-video", mapOf("videoSecond" to ".10"))
            val key = pg.apiKey(a.team)
            val owner = pg.db.queryForObject("SELECT user_id FROM account_api_key WHERE id=?", UUID::class.java, key)!!
            pg.db.update("INSERT INTO billing_native_owner(request_id,key_id) VALUES ('submit',?)", key)
            a.prices.card("buy", CardVersion("CNY", Rates(native = mapOf("videoSecond" to "20".toBigDecimal())),
                effectiveAt = a.at.plusSeconds(20)))
            val original = pg.mapper.createObjectNode().put("requestId", "submit").put("attemptId", "submit-a")
                .put("gatewayStartedAt", a.at.toString()).put("attemptStartedAt", a.at.plusSeconds(1).toString())
            pg.db.update("""INSERT INTO async_task_resource(id,team_id,kind,endpoint_id,public_model,upstream_id,purpose,created_at_ms,media_submission)
                VALUES ('job',?,'media','ep','public','up-job','media_task',?,?::jsonb)""", a.team, a.at.toEpochMilli(), original.toString())
            val observation = a.event("media_upstream_result", "poll1", "poll-a").put("operation", "query")
                .put("startedAt", a.at.plusSeconds(55).toString()).put("nativeTaskId", "up-job").put("taskStatus", "SUCCEEDED").put("usageFinal", true)
            observation.putObject("usage").put("output_video_duration", 3)
            assertTrue(a.events.accept(observation))
            assertEquals("missing_usage", a.row()["purchase_status"])
            val complete = observation.deepCopy().put("requestId", "poll2")
            complete.withObjectProperty("usage").put("duration", BigDecimal("7.630000000000000002"))
            val gate = CyclicBarrier(2)
            Executors.newFixedThreadPool(2).use { pool ->
                val receipts = listOf(a.events, pg.billingEvents()).mapIndexed { index, events ->
                    pool.submit<Boolean> {
                        gate.await(10, TimeUnit.SECONDS)
                        events.accept(complete.deepCopy().put("attemptId", "receipt-$index"))
                    }
                }
                receipts.forEach { assertTrue(it.get(20, TimeUnit.SECONDS)) }
            }
            val row = a.row()
            assertEquals("submit", row["request_id"])
            assertEquals("priced", row["status"])
            money(".7630000000000000002", row["purchase_amount"])
            money(".61040000000000000016", row["sale_amount"])
            val billing = row.getValue("billing_id") as String
            a.ledger.recheck(billing)
            val team = a.teamRows()
            assertEquals(1, team.size())
            assertEquals("submit", team[0]["sourceRequestId"].asString())
            money("7.630000000000000002", team.at("/0/nativeLines/videoSecond/quantity").decimalValue())
            money(".61040000000000000016", team.at("/0/nativeLines/videoSecond/amount").decimalValue())
            assertFalse(team.toString().contains("purchaseBasis"))
            assertFalse(team.toString().contains("baseRate"))
            val receipt = pg.mapper.valueToTree<JsonNode>(a.reports.receipt(owner, a.team, billing))
            val line = receipt.at("/nativeLines/videoSecond")
            assertEquals("PER_SECOND", line.path("unit").asString())
            assertTrue(line.path("quantity").isString && line.path("amount").isString)
            assertEquals("7.630000000000000002", line.path("quantity").asString())
            money(".61040000000000000016", line.path("amount").asString().toBigDecimal())
            assertEquals(setOf("quantity","unit","amount"), line.propertyNames().toSet())
            assertFalse(receipt.has("unitQuote"))
            assertFalse(receipt.path("delivered").asBoolean())
            val statement = pg.mapper.valueToTree<JsonNode>(a.reports.statement(a.team, a.at, a.at.plusSeconds(100)))
            money(".61040000000000000016", statement.at("/totals/0/exact").decimalValue())
            val conflict = complete.deepCopy()
            conflict.withObjectProperty("usage").put("duration", 9)
            assertTrue(a.events.accept(conflict))
            assertEquals("conflicting_records", a.row()["status"])
            money(".7630000000000000002", a.row()["purchase_amount"])
            assertTrue(pg.mapper.valueToTree<JsonNode>(a.reports.statement(a.team, a.at, a.at.plusSeconds(100)))["totals"].isEmpty)
        }
    }

    @Test
    fun `late Ark video delivery and token receipts settle in either order`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val a = Account(pg, "ark-video", mapOf("videoOutputTokens.withoutVideo" to "10"))
            for (linkFirst in listOf(true, false)) {
                val request = UUID.randomUUID()
                val attempt = UUID.randomUUID()
                val native = "ark-$request"
                val origin = pg.mapper.createObjectNode().put("requestId",request.toString()).put("attemptId",attempt.toString())
                    .put("gatewayStartedAt",a.at.toString()).put("attemptStartedAt",a.at.toString()).put("hasInputVideo", false)
                pg.db.update("""INSERT INTO async_task_resource(id,team_id,kind,endpoint_id,public_model,upstream_id,purpose,created_at_ms,
                    submission_request_id,submission_attempt_id,submission_api,media_submission,task_status,meter_status,poll_deadline,timed_out_at)
                    VALUES (?,?,'media','ep','public',?,'media_task',?,?,?,'ark-video',?::jsonb,'running','review',now(),now())""",
                    native,a.team,native,a.at.toEpochMilli(),request,attempt,origin.toString())
                fun receipt() = a.event("media_upstream_result", UUID.randomUUID().toString(), UUID.randomUUID().toString())
                    .put("operation","query").put("nativeTaskId",native).put("taskStatus","SUCCEEDED").put("usageFinal",true)
                val link = receipt().put("resultCount",1)
                val tokens = receipt().apply { putObject("usage").put("completion_tokens",200_000) }
                val receipts = if (linkFirst) listOf(link,tokens) else listOf(tokens,link)
                fun state() = pg.db.queryForObject("SELECT meter_status FROM async_task_resource WHERE id=?",String::class.java,native)
                assertTrue(a.events.accept(receipts.first()))
                assertEquals("review",state())
                repeat(2) { assertTrue(a.events.accept(receipts.last())) }
                assertEquals("collected",state())
                val bill = a.reports.nativeUsage("ep",10,0,request.toString()).single()
                assertEquals("priced",bill["sale_status"])
                money("1.6",bill["sale_amount"])
            }
        }
    }

    @Test
    fun `an image can cost the endpoint before delivery and a missing resolution can be supplied later`() {
        PostgresFixture.dml().use { pg ->
            val a = Account(pg, "openai-images", mapOf("imageOutput.1024x1024" to ".3"))
            val result = a.event("media_upstream_result", "image", "try1").put("operation", "create")
                .put("gatewayStartedAt", a.at.toString()).put("usageFinal", true)
            result.putObject("usage").put("image_count", 2).put("width", 1024)
            a.events.accept(result)
            assertEquals("missing_usage", a.row()["purchase_status"])
            result.withObjectProperty("usage").put("height", 1024)
            a.events.accept(result)
            money(".6", a.row()["purchase_amount"])
            assertEquals("awaiting_outcome", a.row()["sale_status"])
            val receipt = a.event("native_delivery", "image", "try1").put("delivery", "undelivered")
            repeat(2) { a.events.accept(receipt) }
            assertEquals("not_billable", a.row()["sale_status"])
            assertEquals(BigDecimal("-1"), a.row()["sale_amount"])

            val other = receipt.deepCopy().put("requestId", "second").put("attemptId", "try2").put("delivery", "delivered")
            a.events.accept(other)
            val delivered = result.deepCopy().put("requestId", "second").put("attemptId", "try2")
            a.events.accept(delivered)
            val billed = a.reports.nativeUsage("ep", 10, 0, "second").single()
            money(".48", billed["sale_amount"])
            val noPrice = delivered.deepCopy().put("requestId", "third").put("attemptId", "try3")
            noPrice.withObjectProperty("usage").put("width", 2048)
            a.events.accept(noPrice)
            val partial = a.reports.nativeUsage("ep", 10, 0, "third").single()
            assertEquals("priced", partial["purchase_status"])
            money("0",partial["purchase_amount"])
            assertEquals("awaiting_outcome", partial["sale_status"])
            a.events.accept(other.deepCopy().put("requestId", "third").put("attemptId", "try3"))
            money("0", a.reports.nativeUsage("ep", 10, 0, "third").single()["sale_amount"])
        }
    }

    @Test
    fun `two responses in the same socket bill separately without duplicating cached input or replayed turns`() {
        PostgresFixture.dml().use { pg ->
            val a = Account(pg, "dashscope-realtime", mapOf("textInput" to "1", "cachedTextInput" to ".5", "audioInput" to "10",
                "cachedAudioInput" to "3", "textOutput" to "2", "audioOutput" to "8", "searchCall" to "1"))
            val turn = a.event("realtime_response_usage", "socket", "session").put("status", "completed").put("usageFinal", true)
            turn.set("usage", pg.mapper.readTree("""{"input_tokens":31,"output_tokens":7,
                "input_tokens_details":{"text_tokens":11,"audio_tokens":20,"cached_tokens":5},
                "output_tokens_details":{"text_tokens":2,"audio_tokens":5}}"""))
            a.events.accept(turn.put("upstreamResponseId", "r1"))
            assertEquals("missing_usage", a.row()["sale_status"])
            turn.withObjectProperty("usage").withObjectProperty("input_tokens_details").putObject("cached_tokens_details")
                .put("text_tokens", 2).put("audio_tokens", 3)
            for (response in listOf("r1", "r2", "r2", "r1")) assertTrue(a.events.accept(turn.put("upstreamResponseId", response)))
            val rows = a.reports.nativeUsage("ep", 10, 0, "socket")
            assertEquals(2, rows.size)
            for (row in rows) {
                money(".000233", row["purchase_amount"])
                money(".0001864", row["sale_amount"])
            }
            val lines = a.teamRows()[0]["nativeLines"]
            assertEquals(9, lines["textInput"]["quantity"].intValue())
            assertEquals(17, lines["audioInput"]["quantity"].intValue())
            assertEquals(3, lines["cachedAudioInput"]["quantity"].intValue())

            // A newly reported, chargeable search on an already booked turn requires reconciliation.
            turn.put("upstreamResponseId", "r2").withObjectProperty("usage").putObject("plugins").putObject("search").put("count", 1)
            assertTrue(a.events.accept(turn))
            val disputed = a.reports.nativeUsage("ep", 10, 0, "socket").single { it["status"] == "conflicting_records" }
            money(".0001864", disputed["sale_amount"])
            assertTrue((disputed["payload"] as JsonNode).at("/usage/plugins").isMissingNode)
            assertEquals(1, (disputed["conflict_payload"] as JsonNode).at("/usage/plugins/search/count").intValue())
            a.ledger.recheck(disputed["billing_id"] as String)
            assertEquals(2, a.teamRows().size())
        }
    }

    private fun money(expected: String, actual: Any?) {
        assertTrue(actual is BigDecimal && expected.toBigDecimal().compareTo(actual) == 0, "$expected vs $actual")
    }

    @Test fun `blank provider task IDs cannot bind a pending video or price its unverified receipt`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val a = Account(pg, "dashscope-video", mapOf("videoSecond" to ".1"))
            pg.db.update("""INSERT INTO async_task_resource(id,team_id,kind,endpoint_id,public_model,purpose,created_at_ms,media_submission)
                VALUES ('waiting',?,'media','ep','public','media_task',?,?::jsonb)""", a.team, a.at.toEpochMilli(),
                pg.mapper.createObjectNode().put("requestId", "other-request").put("attemptId", "other-attempt")
                    .put("gatewayStartedAt", a.at.toString()).put("attemptStartedAt", a.at.toString()).toString())
            val receipt = a.event("media_upstream_result", "unidentified", "one").put("operation", "create")
                .put("gatewayStartedAt", a.at.toString()).put("taskStatus", "SUCCEEDED").put("usageFinal", true)
            receipt.putObject("usage").put("duration", 8)
            for (blank in listOf("", " \t")) assertTrue(a.events.accept(receipt.deepCopy().put("nativeTaskId", blank)))
            assertTrue(a.events.accept(receipt))
            a.ledger.recheck(a.row().getValue("billing_id") as String)
            val row = a.row()
            assertEquals("attempt:one", row["item_id"])
            assertEquals("unidentified", row["request_id"])
            assertEquals("awaiting_task_binding", row["purchase_status"])
            assertEquals("awaiting_task_binding", row["sale_status"])
            money("-1", row["purchase_amount"])
            money("-1", row["sale_amount"])
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM billing_wallet_entry", Int::class.java))
        }
    }

    @Test fun `a late video receipt keeps the archived task binding and cannot reopen archived metering evidence`() {
        PostgresFixture.dml().use { pg ->
            val a = Account(pg, "dashscope-video", mapOf("videoSecond" to ".1"))
            val service = UUID.randomUUID().toString()
            val credentials = AccountFixture(pg.db, pg.tx).credentials(MockEnvironment().withProperty("control.accounts.admin-token", UUID.randomUUID().toString())
                .withProperty("control.accounts.service-token", service))
            val request = MockHttpServletRequest().apply { addHeader("Authorization", "Bearer $service") }
            val meter = MediaMeterController(credentials, mediaMetering(pg.db, pg.tx, a.events, pg.mapper))
            val original = pg.mapper.createObjectNode().put("requestId", "original").put("attemptId", "original-attempt")
                .put("gatewayStartedAt", a.at.toString()).put("attemptStartedAt", a.at.toString())
            pg.db.update("""INSERT INTO async_task_resource(id,team_id,kind,endpoint_id,public_model,upstream_id,purpose,
                created_at_ms,media_submission,meter_status,next_poll_at,deleted,submission_api)
                VALUES ('archived-job',?,'media','ep','public','vendor-job','media_task',?,?::jsonb,'pending',now(),true,'dashscope-video')""",
                a.team, a.at.toEpochMilli(), original.toString())
            assertTrue(meter.claim(request, setOf("ep")).isEmpty())
            val receipt = a.event("media_upstream_result", "poll", "poll-attempt").put("operation", "query")
                .put("nativeTaskId", "vendor-job").put("taskStatus", "SUCCEEDED").put("usageFinal", true)
            receipt.putObject("usage").put("duration", 8)
            for (blank in listOf("", " \t")) {
                val rejected = assertThrows(ResponseStatusException::class.java) {
                    meter.complete(request, "archived-job", receipt.deepCopy().put("nativeTaskId", blank))
                }
                assertEquals(HttpStatus.BAD_REQUEST, rejected.statusCode)
            }
            meter.complete(request, "archived-job", receipt)
            val row = a.row()
            assertEquals("original", row["request_id"])
            money(".8", row["purchase_amount"])
            assertEquals("pending", pg.db.queryForObject("SELECT meter_status FROM async_task_resource WHERE id='archived-job' AND deleted", String::class.java))

            val bill = row["billing_id"] as String
            pg.db.update("UPDATE billing_native_usage SET deleted=true WHERE billing_id=?", bill)
            assertTrue(a.events.accept(receipt))
            assertTrue(a.reports.nativeUsage("ep", 10, 0,from=a.at.minusSeconds(10),to=a.at.plusSeconds(3600)).isEmpty())
            assertEquals(1, pg.db.queryForObject("SELECT count(*) FROM billing_native_usage WHERE billing_id=? AND deleted", Int::class.java, bill))
            assertEquals(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException::class.java) { a.ledger.recheck(bill) }.statusCode)
        }
    }

    @Test fun `late image usage cannot book a receivable against a withdrawn attempt`() {
        PostgresFixture.dml().use { pg ->
            val a = Account(pg, "openai-images", mapOf("imageOutput.1024x1024" to ".3"))
            a.events.accept(a.event("native_delivery", "image", "attempt").put("delivery", "delivered"))
            val id = a.row().getValue("billing_id") as String
            pg.db.update("UPDATE billing_attempt SET deleted=true WHERE request_id=?", id)
            val receipt = a.event("media_upstream_result", "image", "attempt").put("operation", "create")
                .put("gatewayStartedAt", a.at.toString()).put("usageFinal", true)
            receipt.putObject("usage").put("image_count", 1).put("width", 1024).put("height", 1024)
            assertTrue(a.events.accept(receipt))
            assertEquals(BigDecimal("-1"), a.reports.request(id)["sale_amount"])
            assertEquals(emptyList<Any>(), a.reports.request(id)["attempts"])
        }
    }
}
