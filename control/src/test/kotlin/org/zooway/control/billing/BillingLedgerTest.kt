package org.zooway.control.billing

import org.zooway.common.billing.WalletReservation
import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.AccountFixture
import org.zooway.control.accounts.CatalogTokens
import org.zooway.control.api.admin.billing.BillingController
import org.zooway.control.api.admin.catalog.CatalogAdminController
import org.zooway.control.api.portal.billing.TeamBillingController
import org.zooway.control.api.portal.catalog.CatalogDirectoryController
import org.zooway.control.asTestOperator
import org.zooway.control.billing.ledger.BillingEvidenceJournal
import org.zooway.control.billing.ledger.ChatBillingFacts
import org.zooway.control.billing.ledger.openBillingRequest
import org.zooway.control.billing.ledger.readAttempts
import org.zooway.control.billing.reports.BillingReportQuery
import org.zooway.control.catalog.*
import org.zooway.control.catalog.CatalogAdministration
import org.zooway.control.catalog.directory.ModelDirectory
import org.zooway.control.config.InferenceRetention
import org.zooway.control.config.LocalLogSettings
import org.zooway.control.observability.fixture.inferenceRecords
import org.zooway.control.observability.fixture.reportIngestion
import org.zooway.control.observability.fixture.requestArchives
import org.zooway.control.observability.fixture.traceService
import org.zooway.control.observability.local.LocalLogService
import org.zooway.control.observability.traffic.CustomerRateHistoryQuery
import org.zooway.control.pageApi
import org.zooway.control.pageResult
import org.zooway.control.pricing.*
import org.zooway.control.pricing.PricingQuery
import org.zooway.control.accounts.management.AccountAdministrationService.NewTeam
import org.zooway.control.config.SystemConfigRepo
import org.zooway.control.reporting.operatingAmounts
import java.math.BigDecimal
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.http.HttpStatus
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.util.unit.DataSize
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

internal class BillingLedgerTest {
    internal class Accounts(val pg: PostgresFixture) {
        val team: UUID = UUID.randomUUID()
        val customer = "public-chat"
        val ledger = billingLedger(pg.db, pg.tx, pg.mapper, PricingQuery(pg.db))
        val events = pg.billingEvents(ledger)
        val reports = BillingReportQuery(pg.db, pg.tx, pg.mapper)
        val statements = supplierStatements(reports, pg.db, pg.tx, pg.mapper)
        val key = UUID.randomUUID().toString()
        val catalog = CatalogAdminController(CatalogTokens(key, null), CatalogAdministration(CatalogDatabase(pg.db, pg.tx)))
        private val adminRequest = MockHttpServletRequest().asTestOperator().apply { addHeader("Authorization", "Bearer $key") }
        val fixture = AccountFixture(pg.db, pg.tx)
        val credentials = fixture.credentials(MockEnvironment().withProperty("control.accounts.admin-token", key)
            .withProperty("control.accounts.service-token", UUID.randomUUID().toString()))
        val prices = pricingAdmin(pg.db, pg.tx)
        val accepted: Instant

        init {
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?, 'enterprise')", team)
            catalog.vendor(adminRequest, "vendor", CatalogParty("Model maker"))
            catalog.provider(adminRequest, "provider", CatalogParty("Cloud"))
            catalog.model(adminRequest, "type", CatalogModel("vendor", "Chat", "chat"))
            prices.card("buy", CardVersion("CNY", Rates("1".toBigDecimal(), "4".toBigDecimal(), "8".toBigDecimal())))
            for (id in listOf("A", "B")) {
                catalog.endpoint(adminRequest, id, CatalogEndpoint("provider", "type", setOf("openai-chat")))
                prices.endpoint(id, "PURCHASE", EndpointVersion(cardId = "buy"))
                prices.endpoint(id, "SALE", EndpointVersion("COST_PLUS", currency = "CNY", multiplier = "1.2".toBigDecimal()))
            }
            pg.db.update("UPDATE catalog_endpoint SET validation_status='passed',approved_protocols=protocols WHERE id IN ('A','B')")
            catalog.publication(adminRequest, customer, CatalogPublication("type", listOf(PublishedEndpoint("A"), PublishedEndpoint("B"))))
            prices.group("S", GroupVersion("0.2".toBigDecimal()))
            prices.team(team, TeamVersion("S"))
            prices.policy(customer, PolicyVersion(listOf(QuoteRule("public", "ENDPOINT_LIST"))))
            accepted = pg.db.queryForObject("SELECT clock_timestamp()", java.sql.Timestamp::class.java)!!.toInstant()
        }

        fun outcome(id: String, attempt: String, delivery: String = "delivered") = pg.mapper.createObjectNode().apply {
            put("schemaVersion", 2).put("event", "request_outcome").put("service", "gateway")
                .put("requestId", id).put("attemptId", attempt).put("timestamp", accepted.plusSeconds(3).toString())
                .put("startedAt", accepted.toString()).put("publicModel", customer).put("teamId", team.toString())
                .put("delivery", delivery).put("deliveredAttemptId", attempt.takeIf { delivery == "delivered" })
        }

        fun finish(id: String, attempt: String, endpoint: String, hit: Long, miss: Long, output: Long): ObjectNode {
            val event = pg.mapper.createObjectNode().put("schemaVersion", 2).put("event", "attempt_finished").put("service", "protocol")
                .put("timestamp", accepted.plusSeconds(5).toString()).put("startedAt", accepted.toString())
                .put("requestId", id).put("attemptId", attempt).put("providerId", "provider").put("endpointId", endpoint)
                .put("publicModel", customer).put("usageFinal", true)
            event.putObject("reconciliation").put("status", "consistent").put("cacheHitTokens", hit)
                .put("cacheMissTokens", miss).put("inputTokens", hit + miss).put("outputTokens", output)
                .put("totalTokens", hit + miss + output)
            return event
        }
    }

    private fun Accounts.refusal(id: String, status: Int, kind: String?, attempt: String = "one"): ObjectNode {
        val event = finish(id, attempt, "A", 0, 0, 0).put("reason", "http_error")
            .put("httpStatus", status).putNull("usageFinal").put("channelCompleted", false)
        val meter = event.putObject("reconciliation").put("status", "unknown")
        if (kind != null) meter.put("rejection", kind)
        return event
    }

    @Test fun internalDepartmentsRetainPurchaseAndUsageAcrossPresetChanges() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val fixture = AccountFixture(pg.db, pg.tx)
            val site = SystemConfigRepo(pg.db)
            val admin = fixture.administration
            val department = NewTeam("research", internalUse = true)
            fun rejected(status: Int, action: () -> Unit) {
                val error = assertThrows(ResponseStatusException::class.java) { action() }
                assertEquals(status, error.statusCode.value())
            }
            site.patchSite(mapOf("sitePreset" to "b2b"))
            rejected(403) { admin.createTeam(department, false) }
            site.patchSite(mapOf("sitePreset" to "internal"))
            rejected(403) { admin.createTeam(NewTeam("commercial", "POSTPAID"), false) }
            rejected(400) { admin.createTeam(department.copy(creditLimit = BigDecimal.ZERO), true) }
            rejected(400) { admin.createTeam(department.copy(billingMode = "PREPAID"), false) }
            val id = admin.createTeam(department, false).id
            admin.createTeam(NewTeam("a commercial team"), false)
            val departments = admin.teamsPage(1, 1, excludeDiagnostic = true, internalOnly = true)
            assertEquals(1L, departments["total"])
            assertEquals(id, ((departments["items"] as List<*>).single() as Map<*, *>)["id"])
            assertEquals(true, admin.team(id)["internalUse"])
            assertEquals("POSTPAID", admin.team(id)["billingMode"])
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM billing_wallet WHERE team_id=?", Int::class.java, id))
            rejected(409) { fixture.wallets.funding.configure(id, "PREPAID", "CNY") }
            val a = Accounts(pg)
            val prices = PricingQuery(pg.db)
            assertEquals("INTERNAL", prices.teamQuote(id, a.customer, listOf("A"), a.accepted)?.get("mode"))
            val delivered = a.outcome("dept", "two").put("teamId", id.toString())
            a.events.accept(a.finish("dept", "one", "A", 100_000, 0, 0))
            a.events.accept(delivered)
            assertEquals("awaiting_usage", a.reports.request("dept")["sale_status"])
            site.patchSite(mapOf("sitePreset" to "b2c"))
            val finish = a.finish("dept", "two", "B", 0, 1_000_000, 0)
            a.events.accept(finish)
            a.events.accept(delivered)
            a.events.accept(finish)
            a.ledger.recheck("dept")
            val charges = pg.db.queryForList("""SELECT purchase_amount, cache_miss FROM billing_attempt
                WHERE request_id='dept' ORDER BY endpoint_id""")
            assertEquals(2, charges.size)
            assertMoney("0.1", charges[0]["purchase_amount"] as BigDecimal)
            assertMoney("4", charges[1]["purchase_amount"] as BigDecimal)
            assertEquals(1_000_000L, charges[1]["cache_miss"])
            assertEquals("not_billable", a.reports.request("dept")["sale_status"])
            assertTrue(a.reports.pending(10, 0).isEmpty())
            a.events.accept(a.finish("customer", "one", "B", 0, 1_000_000, 0))
            a.events.accept(a.outcome("customer", "one"))
            assertMoney("0.96", a.reports.request("customer")["sale_amount"] as BigDecimal)
        }
    }

    @Test fun preExecutionRejectionsCloseOnce() {
        PostgresFixture.dml().use { pg ->
            val a = Accounts(pg)
            for ((status, kind) in mapOf(400 to "INVALID_PARAMETER", 401 to "AUTHENTICATION", 403 to "PERMISSION",
                    422 to "VALIDATION", 429 to "RATE_LIMIT")) {
                val id = "reject-$status"
                val event = a.refusal(id, status, kind)
                a.events.accept(event)
                a.events.accept(a.outcome(id, "one", "undelivered"))
                a.events.accept(event)
                a.ledger.recheck(id)
                val row = pg.db.queryForMap("""SELECT purchase_status,purchase_amount,purchase_currency,usage_status,cache_hit,
                    cache_miss,output_tokens,purchase_quote->>'reason' reason,purchase_quote->>'rejection' rejection
                    FROM billing_attempt WHERE request_id=?""",id)
                assertEquals("priced", row["purchase_status"])
                assertMoney("0", row["purchase_amount"] as BigDecimal)
                assertEquals("CNY", row["purchase_currency"])
                assertEquals("not_billable", row["usage_status"])
                assertEquals("rejected_before_execution", row["reason"])
                assertEquals(kind, row["rejection"])
                for (key in listOf("cache_hit","cache_miss","output_tokens")) assertEquals(-1L, row[key])
                assertEquals("not_billable", a.reports.request(id)["sale_status"])
            }
            val zero = BigInteger.ZERO
            val supplier = SupplierStatement("A", a.accepted.minusSeconds(1), a.accepted.plusSeconds(1),
                zero, zero, zero, zero, "CNY", BigDecimal.ZERO, cacheWrite1hTokens = zero)
            assertEquals("matched", a.reports.compare(supplier)["status"])
            assertTrue(a.reports.pending(10,0).isEmpty())
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM billing_wallet_entry", Int::class.java))
        }
    }

    @Test fun rejectionDoesNotHideUsageOrUncertainty() {
        PostgresFixture.dml().use { pg ->
            val a = Accounts(pg)
            val charged = a.finish("measured", "one", "A", 0, 1000000, 0)
                .put("reason", "http_error").put("httpStatus", 400)
            (charged.get("reconciliation") as ObjectNode).put("rejection", "INVALID_PARAMETER")
            a.events.accept(charged)
            a.events.accept(a.outcome("measured", "one", "undelivered"))
            assertMoney("4", pg.db.queryForObject("SELECT purchase_amount FROM billing_attempt WHERE request_id='measured'",
                BigDecimal::class.java)!!)
            val partial = a.refusal("partial", 400, "INVALID_PARAMETER")
            (partial.get("reconciliation") as ObjectNode).put("inputTokens", 9)
            val uncertain = listOf(partial, a.refusal("generic", 400, null), a.refusal("unknown",403,null),
                a.refusal("wrong-status",500,"INVALID_PARAMETER"), a.refusal("timeout",429,"RATE_LIMIT").put("reason","deadline"),
                a.refusal("disconnect",401,"AUTHENTICATION").put("reason","cancelled"),
                a.refusal("provisional",400,"INVALID_PARAMETER").put("usageFinal", false))
            for (event in uncertain) {
                val id = event.path("requestId").asString()
                a.events.accept(event)
                a.events.accept(a.outcome(id, "one", "undelivered"))
                a.ledger.recheck(id)
            }
            val pending = a.reports.pending(20,0)
            assertEquals(uncertain.map { it.path("requestId").asString() }.toSet(),pending.map { it["request_id"] }.toSet())
            assertTrue(pending.all { it["side"]=="purchase" && it["status"]=="missing_usage" })
        }
    }

    @Test fun rejectedAttemptAndSuccessfulRetryStaySeparate() {
        PostgresFixture.dml().use { pg ->
            val a = Accounts(pg)
            val id = "retry"
            val first = a.refusal(id,429,"RATE_LIMIT")
            val second = a.finish(id,"two","B",0,1000000,0)
            val outcome = a.outcome(id,"two").put("attemptCount",2).put("httpStatus",200)
            repeat(2) {
                a.events.acceptBatch(listOf(outcome, second, first))
                a.ledger.recheck(id)
            }
            val rows = pg.db.queryForList("SELECT purchase_amount FROM billing_attempt WHERE request_id=? ORDER BY attempt_id",id)
            assertEquals(2, rows.size)
            assertMoney("0", rows[0]["purchase_amount"] as BigDecimal)
            assertMoney("4", rows[1]["purchase_amount"] as BigDecimal)
            assertMoney("0.96", a.reports.request(id)["sale_amount"] as BigDecimal)
            assertTrue(a.reports.pending(10,0).isEmpty())
        }
    }

    @Test fun `a personal receipt shows only the delivered attempt and preserves unknown usage until it arrives`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val a = Accounts(pg)
            val key = pg.apiKey(a.team)
            val id = UUID.randomUUID().toString()
            val http = MockMvcBuilders.standaloneSetup(TeamBillingController(a.credentials, a.reports)).pageApi(pg.mapper).build()
            fun session(keyId: UUID): String {
                val user = pg.db.queryForObject("SELECT user_id FROM account_api_key WHERE id=?", UUID::class.java, keyId)!!
                return a.fixture.sessionManager.loginPortal(user, "user-$user", "test")
            }
            val owner = session(key)
            val peer = session(pg.apiKey(a.team))
            fun receipt(token: String) = http.perform(get("/account/teams/{team}/billing/requests/{requestId}", a.team, id)
                .header("Authorization", "Bearer $token")).andReturn().response.pageResult(pg.mapper)["data"]
            val counts = listOf("cacheHitTokens", "cacheMissTokens", "cacheWriteTokens", "outputTokens")
            val invisible = pg.mapper.readTree("""{"ready":false}""")
            assertEquals(invisible, receipt(owner))

            a.fixture.wallets.funding.configure(a.team, "POSTPAID", "CNY", BigDecimal.TEN)
            pg.db.update("UPDATE catalog_model SET context_window=1000000,max_output_tokens=100000,last_update_time=clock_timestamp() WHERE id='type'")
            a.fixture.wallets.admission.reserve(WalletReservation.Request(a.team, id, a.customer, "openai-chat",
                listOf("A", "B"), a.accepted, "test-node", key))
            val held = receipt(owner)
            assertEquals("held", held["holdState"].asString())
            assertEquals("POSTPAID", held["billingMode"].asString())
            assertEquals("-1", held["debitedAmount"].asString())
            assertEquals(a.customer, held["publicModel"].asString())
            assertFalse(held["delivered"].booleanValue())
            assertTrue(held["acceptedAt"].isNull)
            assertEquals(invisible, receipt(peer))
            a.events.accept(a.finish("another-request", "second", "A", 52, 22, 10))
            a.events.accept(a.finish(id, "first", "A", 19, 89, 40))
            a.events.accept(a.outcome(id, "second").put("keyId", key.toString()).put("attemptCount", 2))
            val waiting = receipt(owner)
            assertEquals("-1", waiting["saleAmount"].asString())
            assertFalse(waiting["delivered"].booleanValue())
            assertEquals(listOf(-1L, -1L, -1L, -1L), counts.map { waiting[it].longValue() })

            val second = a.finish(id, "second", "B", 0, 80, 5)
            second.withObjectProperty("reconciliation").put("cacheWriteTokens", 40)
            a.events.accept(second)
            val paid = receipt(owner)
            assertEquals(setOf("ready", "requestId", "publicModel", "acceptedAt", "saleStatus", "saleAmount", "saleCurrency",
                "teamId", "keyId", "credentialKind", "protocol", "delivered",
                "billingMode", "debitedAmount", "debitedCurrency", "cacheWrite1hTokens", "nativeLines",
                "holdState", "holdAmount", "holdCurrency", "holdWalletBacked", "holdReason") + counts, paid.propertyNames().toSet())
            assertEquals(a.team.toString(), paid["teamId"].asString())
            assertEquals(key.toString(), paid["keyId"].asString())
            assertEquals("personal", paid["credentialKind"].asString())
            assertEquals("openai-chat", paid["protocol"].asString())
            assertTrue(paid["delivered"].booleanValue())
            assertEquals(a.customer, paid["publicModel"].asString())
            assertEquals(pg.mapper.valueToTree<JsonNode>(java.sql.Timestamp.from(a.accepted)), paid["acceptedAt"])
            assertEquals(listOf(0L, 80L, 40L, 5L), counts.map { paid[it].longValue() })
            assertMoney("0.0000864", paid["saleAmount"].asString().toBigDecimal())
            assertEquals("POSTPAID", paid["billingMode"].asString())
            assertEquals("-1", paid["debitedAmount"].asString())
            assertEquals("", paid["debitedCurrency"].asString())
            assertEquals(-1L, paid["cacheWrite1hTokens"].longValue())
            assertEquals(pg.mapper.createObjectNode(), paid["nativeLines"])
            a.fixture.wallets.funding.configure(a.team, "PREPAID", "CNY")
            assertEquals(paid, receipt(owner))
            assertEquals(invisible, receipt(peer))
            pg.db.update("UPDATE account_api_key SET deleted=true,last_update_time=clock_timestamp() WHERE id=?", key)
            assertEquals(paid, receipt(owner))
        }
    }

    @Test fun `complete single attempt in one delivery matches separate commits in any arrival order`() {
        PostgresFixture.dml().use { pg ->
            val a = Accounts(pg)
            fun process(id: String, together: Boolean, order: List<Int>): Map<String, Any?> {
                val finish = a.finish(id, "one", "A", 7, 3, 2).put("api", "openai-chat")
                    .put("reason", "done").put("httpStatus", 200).put("channelCompleted", true)
                val start = pg.mapper.createObjectNode().put("schemaVersion", 2).put("service", "protocol")
                    .put("requestId", id).put("attemptId", "one").put("event", "attempt_started")
                    .put("timestamp", a.accepted.toString()).put("providerId", "provider")
                    .put("endpointId", "A").put("publicModel", a.customer).put("api", "openai-chat")
                val outcome = a.outcome(id, "one").put("dispatched", true).put("attemptCount", 1)
                    .put("signal", "onComplete").put("httpStatus", 200).put("api", "openai-chat")
                val rows = order.map(listOf(start, finish, outcome)::get)
                if (together) assertTrue(a.events.acceptBatch(rows)) else rows.forEach { assertTrue(a.events.acceptBatch(listOf(it))) }
                assertTrue(a.events.acceptBatch(rows))
                return pg.db.queryForMap("""SELECT r.sale_status,r.sale_amount,r.hold_state,a.purchase_status,a.purchase_amount,
                    a.usage_status,a.output_tokens,(SELECT count(*) FROM billing_evidence WHERE request_id=r.request_id) AS receipts
                    FROM billing_request r JOIN billing_attempt a USING(request_id,ledger_week) WHERE r.request_id=?""", id)
            }
            val oracle = process("ordered", false, listOf(0, 1, 2))
            assertEquals("priced", oracle["sale_status"])
            assertEquals(3L, oracle["receipts"])
            assertEquals(oracle, process("combined", true, listOf(0, 1, 2)))
            assertEquals(oracle, process("reversed", true, listOf(2, 1, 0)))
        }
    }

    @Test fun `one batch uses each request's effective purchase version and contracted group discount`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val a = Accounts(pg)
            val cut = a.prices.card("buy",CardVersion("CNY", Rates(cacheMiss=BigDecimal("9")))).effectiveAt
            val discount = a.prices.group("S",GroupVersion(BigDecimal("0.5"))).effectiveAt
            val samples = listOf(Triple("earlier",a.accepted,"0.96"), Triple("new-rate",cut,"2.16"),
                Triple("new-discount",discount,"5.4"))
            val batch = samples.flatMap { (id,at,_) -> listOf(
                a.finish(id,"one","A",0,1_000_000,0).put("startedAt",at.toString()),
                a.outcome(id,"one").put("startedAt",at.toString())) }
            repeat(2) { assertTrue(a.events.acceptBatch(batch)) }
            for ((id,_,expected) in samples) assertMoney(expected,pg.db.queryForObject(
                "SELECT sale_amount FROM billing_request WHERE request_id=?",BigDecimal::class.java,id)!!)
            assertEquals(6,pg.db.queryForObject("SELECT count(*) FROM billing_evidence",Int::class.java))
        }
    }

    @Test fun `late usage on an already posted sale makes its original Key window exportable again`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val a = Accounts(pg)
            val key = pg.apiKey(a.team)
            val id = "posted-before-other-receipt"
            val end = Instant.now().epochSecond / 10
            val bucket = end - 120
            val original = java.sql.Timestamp.from(Instant.ofEpochSecond(bucket*10))
            // Bind this opaque ID to the original window's UTC week before either receipt arrives.
            pg.tx.executeWithoutResult { pg.db.openBillingRequest(id,original.toInstant()) }
            a.events.accept(a.finish(id,"delivered","B",4,6,5))
            a.events.accept(a.outcome(id,"delivered").put("keyId",key.toString()).put("attemptCount",2))
            val amount = pg.db.queryForObject("SELECT sale_amount FROM billing_request WHERE request_id=?",BigDecimal::class.java,id)!!
            assertTrue(amount.signum() > 0)
            pg.db.update("UPDATE billing_request SET accepted_at=?, last_update_time=? WHERE request_id=?",original,original,id)
            val history = CustomerRateHistoryQuery(pg.db)
            fun changed() = history.exportWindows(bucket,end-1,end,Instant.now())
            assertFalse(bucket in changed())
            val late = a.finish(id,"another","A",2,0,1)
            repeat(2) { assertTrue(a.events.accept(late)) }
            assertTrue(bucket in changed())
            val point = history.points(bucket,bucket+1,key).single()
            assertEquals(18,point.knownTokens.intValueExact())
            assertEquals(0L,point.pendingTokenItems)
            assertEquals(amount,pg.db.queryForObject("SELECT sale_amount FROM billing_request WHERE request_id=?",BigDecimal::class.java,id))
        }
    }

    @Test
    fun `late final usage and log replays preserve both purchases and charge the contracted team once`(@TempDir root: Path) {
        PostgresFixture.open().use { pg ->
            val a = Accounts(pg)
            val request = "retried-sse"
            val first = a.finish(request, "a1", "A", 0, 1000000, 0).put("providerResponseId", "vendor\u0000id")
            val last = a.finish(request, "a2", "B", 100000, 200000, 50000)
            val outcome = a.outcome(request, "a2")
            val receiver = reportIngestion(pg.db, pg.tx, pg.mapper, traceService(pg.db, pg.mapper), a.events::acceptBatch,
                inferenceRecords(pg.db, pg.mapper, InferenceRetention(Duration.ofDays(30)), pg.tx), pg.requestHistory(),
                requestArchives(pg.db, InferenceRetention(Duration.ofDays(30)), pg.tx))
            val segment = "a".repeat(64)
            fun send(role: String, event: ObjectNode, position: Long = 0): Long {
                val body = (pg.mapper.writeValueAsString(event) + "\n").toByteArray()
                val ack = receiver.receive(role, role + "-pod", "billing", segment, position, body)
                assertEquals(204, ack.status)
                return ack.offset!!
            }
            val offset = send("protocol", first)
            send("gateway", outcome)
            assertEquals("awaiting_usage", a.reports.request(request)["sale_status"])
            // An operator changes both configurations after admission. Backfilled usage uses the original versions.
            a.prices.group("S", GroupVersion("0.4".toBigDecimal()))
            a.prices.card("buy", CardVersion("CNY", Rates(BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN)))
            val file = Files.createDirectories(root.resolve("protocol/pod-1")).resolve("billing.jsonl")
            Files.writeString(file, listOf(first, last).joinToString("\n", postfix = "\n"))
            val local = LocalLogService(pg.mapper, LocalLogSettings(root.toString(), Duration.ofSeconds(2), 100, DataSize.ofMegabytes(1)), a.events::acceptBatch)
            try {
                local.poll()
                assertFalse(local.status.retrying)
                assertEquals("priced", a.reports.request(request)["sale_status"])
            } finally {
                local.stop()
            }
            repeat(2) { send("protocol", last, offset) }
            val detail = pg.mapper.valueToTree<tools.jackson.databind.JsonNode>(a.reports.request(request))
            assertEquals(2, detail["attempts"].size())
            assertEquals(listOf("4", "1.3"), detail["attempts"].values().map { it["purchase_amount"].decimalValue().stripTrailingZeros().toPlainString() })
            assertMoney("0.312", detail["sale_amount"].decimalValue())
            assertMoney("1.56", detail["sale_quote"]["amountBeforeDiscount"].decimalValue())
            val from = a.accepted.minusSeconds(1)
            val to = a.accepted.plusSeconds(1)
            val adjustment = Adjustment("CNY", "-0.002".toBigDecimal(), "Contract credit")
            val correction = UUID.randomUUID()
            repeat(2) { a.ledger.adjust(request, correction, adjustment, pg.financeActor) }
            assertThrows(ResponseStatusException::class.java) { a.ledger.adjust(request, correction, adjustment.copy(reason = "Other"), pg.financeActor) }
            val statement = pg.mapper.valueToTree<tools.jackson.databind.JsonNode>(a.reports.statement(a.team, from, to))
            assertMoney("0.310", statement["totals"][0]["exact"].decimalValue())
            assertMoney("0.31", statement["totals"][0]["rounded"].decimalValue())
            val line = a.reports.teamRequests(a.team, from, to, 10, 0).single()
            assertMoney("0.312", line["amount"] as BigDecimal)
            assertFalse(line.toString().contains("purchaseBasis"))
            assertTrue(a.reports.teamRequests(UUID.randomUUID(), from, to, 10, 0).isEmpty())
            val supplier = SupplierStatement("B", from, to, 100000.toBigInteger(), 200000.toBigInteger(), 50000.toBigInteger(),
                currency = "CNY", amount = "1.30".toBigDecimal())
            assertEquals("matched", a.reports.compare(supplier)["status"])
            assertEquals("mismatch", a.reports.compare(supplier.copy(cacheMissTokens = BigInteger.ZERO))["status"])
            assertEquals("pending", a.reports.compare(supplier.copy(cacheWriteTokens = BigInteger.ZERO))["status"])
            assertEquals("no_records", a.reports.compare(supplier.copy(from = to, to = to.plusSeconds(1)))["status"])
            val invoice = supplier.copy(amount = "1.35".toBigDecimal())
            a.statements.recordSupplier("invoice-1", invoice, pg.financeActor)
            a.ledger.adjust(request, UUID.randomUUID(), Adjustment("CNY", "0.05".toBigDecimal(), "Supplier adjustment", "a2"), pg.financeActor)
            a.statements.recordSupplier("invoice-1", invoice, pg.financeActor)
            val comparisons = pg.mapper.valueToTree<tools.jackson.databind.JsonNode>(a.reports.supplier("B", "invoice-1"))
            assertEquals("mismatch", comparisons["firstComparison"]["status"].asString())
            assertEquals("matched", comparisons["currentComparison"]["status"].asString())
            assertThrows(ResponseStatusException::class.java) { a.statements.recordSupplier("invoice-1", supplier, pg.financeActor) }
            pg.db.update("INSERT INTO billing_request(request_id,first_seen_at) VALUES ('other-charge',now())")
            val wrongBill = assertThrows(ResponseStatusException::class.java) {
                a.ledger.adjust("other-charge", UUID.randomUUID(), Adjustment("CNY", BigDecimal.ONE, "Wrong request", "a2"), pg.financeActor)
            }
            assertEquals(400, wrongBill.statusCode.value())
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM billing_adjustment WHERE request_id='other-charge'", Int::class.java))
        }
    }

    @Test
    fun `booked receipt fingerprints and original rate versions survive expiry and a late conflict`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val a = Accounts(pg)
            val id = "compact-priced"
            val finish = a.finish(id,"one","B",17,53,2).put("providerRequestId","vendor-1").putNull("channelCompleted")
            val outcome = a.outcome(id,"one").put("dispatched",true)
            val start = pg.mapper.createObjectNode().put("schemaVersion",2).put("service","protocol").put("event","attempt_started")
                .put("timestamp",a.accepted.toString()).put("requestId",id).put("attemptId","one")
                .put("endpointId","B").put("providerId","provider").put("publicModel",a.customer)
            // Terminal and delivery arrive before start. The late start still gets its compact immutable identity.
            listOf(finish,outcome,start).forEach { assertTrue(a.events.accept(it)) }
            val stored = pg.db.queryForMap("""SELECT octet_length(start_fingerprint)+octet_length(finish_fingerprint)+
                octet_length(outcome_fingerprint) AS digest_bytes,start_fact,finish_fact,outcome_fact,purchase_quote,sale_quote
                FROM billing_attempt JOIN billing_request USING(request_id) WHERE request_id=?""",id)
            assertEquals(96,stored["digest_bytes"])
            for (key in listOf("start_fact","finish_fact","outcome_fact","sale_quote","purchase_quote"))
                assertFalse(stored[key].toString().contains("_digest"))
            val fact = pg.mapper.readTree(stored["finish_fact"].toString())
            assertFalse(fact.has("endpointId"))
            assertFalse(fact.path("reconciliation").has("cacheHitTokens"))
            val restored = requireNotNull(pg.db.readAttempts(ChatBillingFacts(pg.mapper),id,conflictsOnly=false)["one"]?.finish)
            assertFalse(restored.has("api"))
            assertTrue(restored.get("channelCompleted").isNull)
            for (key in listOf("sale_quote","purchase_quote")) {
                val price = pg.mapper.readTree(stored[key].toString())
                assertFalse(price.has("baseRates") || price.has("payableRates") || price.has("lines"))
                assertFalse(price.path("purchaseBasis").has("rates"))
            }
            val first = pg.mapper.valueToTree<tools.jackson.databind.JsonNode>(a.reports.request(id))
            val future = a.accepted.plus(Duration.ofDays(4))
            pg.partitions().evidence(future.atZone(java.time.ZoneOffset.UTC).toLocalDate())
            pg.db.update("UPDATE pricing_card_version SET deleted=true WHERE card_id='buy'")
            a.prices.card("buy",CardVersion("CNY",Rates(BigDecimal.TEN,BigDecimal.TEN,BigDecimal.TEN)))
            val journal = BillingEvidenceJournal(pg.mapper,clock=java.time.Clock.fixed(future,java.time.ZoneOffset.UTC))
            val receiver = pg.billingEvents(billingLedger(pg.db,pg.tx,pg.mapper,PricingQuery(pg.db),journal))
            val reports = BillingReportQuery(pg.db,pg.tx,pg.mapper,journal)
            listOf(start,finish,outcome).forEach { assertTrue(receiver.accept(it)) }
            val historical = pg.mapper.valueToTree<tools.jackson.databind.JsonNode>(reports.request(id))
            assertEquals(first["sale_quote"],historical["sale_quote"])
            assertEquals(first.at("/attempts/0/purchase_quote"),historical.at("/attempts/0/purchase_quote"))
            val changed = finish.deepCopy().put("providerRequestId","vendor-2")
            repeat(2) { assertTrue(receiver.accept(changed)) }
            val disputed = pg.mapper.valueToTree<tools.jackson.databind.JsonNode>(reports.request(id))
            assertTrue(disputed["evidenceExpired"].booleanValue())
            assertEquals(first["sale_amount"],disputed["sale_amount"])
            assertText("conflicting_records", disputed.path("sale_status"))
            assertText("vendor-1", disputed.at("/attempts/0/receiptReview/finish/conflict/differences/providerRequestId/first"))
            assertText("vendor-2", disputed.at("/attempts/0/receiptReview/finish/conflict/differences/providerRequestId/conflicting"))
        }
    }

    @Test
    fun `settled chat drops all three receipt objects and preserves expired conflict evidence and exact charges`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val a = Accounts(pg)
            val priced = listOf("while-raw-exists","after-raw-expires")
            fun start(id: String) = pg.mapper.createObjectNode().put("schemaVersion",2).put("service","protocol").put("event","attempt_started")
                .put("timestamp",a.accepted.toString()).put("requestId",id).put("attemptId","one")
                .put("endpointId","B").put("providerId","provider").put("publicModel",a.customer)
            fun finish(id: String) = a.finish(id,"one","B",17,53,2).put("providerRequestId","first-vendor-ref")
            fun outcome(id: String) = a.outcome(id,"one").put("dispatched",true).put("attemptCount",1)
            val late = "delivered-before-usage"
            for (event in listOf(start(late),outcome(late))) assertTrue(a.events.accept(event))
            assertTrue(pg.db.queryForObject("""SELECT sale_amount=-1 AND outcome_fact<>'{}' AND start_fact<>'{}'
                AND octet_length(finish_fingerprint)=0 FROM billing_request JOIN billing_attempt USING(request_id,ledger_week)
                WHERE request_id=?""",Boolean::class.java,late)!!)
            repeat(2) { assertTrue(a.events.accept(finish(late))) }
            assertTrue(pg.db.queryForObject("""SELECT sale_amount=0.0000588 AND start_fact='{}' AND finish_fact='{}'
                AND outcome_fact='{}' FROM billing_request JOIN billing_attempt USING(request_id,ledger_week)
                WHERE request_id=?""",Boolean::class.java,late)!!)
            for (id in priced) {
                for (event in listOf(start(id),finish(id),outcome(id))) assertTrue(a.events.accept(event))
                assertTrue(pg.db.queryForObject("""SELECT start_fact='{}' AND finish_fact='{}' AND outcome_fact='{}'
                    AND octet_length(start_fingerprint)=32 AND octet_length(finish_fingerprint)=32 AND octet_length(outcome_fingerprint)=32
                    AND NOT jsonb_exists(purchase_quote,'quantities') AND NOT jsonb_exists(sale_quote,'quantities')
                    FROM billing_request JOIN billing_attempt USING(request_id,ledger_week) WHERE request_id=?""",Boolean::class.java,id)!!)
                a.ledger.recheck(id)
                val detail = pg.mapper.valueToTree<tools.jackson.databind.JsonNode>(a.reports.request(id))
                assertText("priced", detail.path("sale_status"))
                assertEquals(0,BigDecimal("0.0000588").compareTo(detail["sale_amount"].decimalValue()))
                assertEquals(53L,detail.at("/sale_quote/lines/cacheMiss/tokens").longValue())
                assertText("B", detail.at("/attempts/0/purchase_quote/endpointId"))
            }
            val live = priced.first()
            assertTrue(a.events.accept(finish(live).put("providerRequestId","second-vendor-ref")))
            val beforeDrop = pg.mapper.valueToTree<tools.jackson.databind.JsonNode>(a.reports.request(live))
            assertText("first-vendor-ref", beforeDrop.at("/attempts/0/receiptReview/finish/conflict/differences/providerRequestId/first"))
            val future = a.accepted.plus(Duration.ofDays(4))
            pg.partitions().evidence(future.atZone(java.time.ZoneOffset.UTC).toLocalDate())
            val journal = BillingEvidenceJournal(pg.mapper,clock=java.time.Clock.fixed(future,java.time.ZoneOffset.UTC))
            val receiver = pg.billingEvents(billingLedger(pg.db,pg.tx,pg.mapper,PricingQuery(pg.db),journal))
            val id = priced.last()
            for (event in listOf(outcome(id),finish(id),start(id))) assertTrue(receiver.accept(event))
            val change = finish(id).put("providerRequestId","second-vendor-ref")
            repeat(2) { assertTrue(receiver.accept(change)) }
            val r = BillingReportQuery(pg.db,pg.tx,pg.mapper,journal)
            val after = pg.mapper.valueToTree<tools.jackson.databind.JsonNode>(r.request(id))
            val conflict = after.at("/attempts/0/receiptReview/finish/conflict")
            assertText("conflicting_records", after.path("sale_status"))
            assertTrue(conflict.path("firstPayloadExpired").booleanValue())
            assertText(pg.mapper.writeValueAsString(change), conflict.path("conflictingReportJson"))
            assertNotEquals(conflict.path("firstFingerprint"),conflict.path("conflictingFingerprint"))
            assertEquals(0,BigDecimal("0.0000588").compareTo(after["sale_amount"].decimalValue()))
        }
    }

    @Test
    fun `supplier reconciliation can detect a wrong write TTL even when total writes agree`() {
        PostgresFixture.dml().use { pg ->
            val a = Accounts(pg)
            val finished = a.finish("kimi-ttl", "one", "B", 20, 80, 5)
            finished.withObjectProperty("reconciliation").put("cacheWriteTokens", 40).put("cacheWrite1hTokens", 10)
            assertTrue(a.events.accept(finished))
            val correct = SupplierStatement("B", a.accepted, a.accepted.plusSeconds(1), 20.toBigInteger(),
                80.toBigInteger(), 5.toBigInteger(), cacheWriteTokens = 40.toBigInteger(), cacheWrite1hTokens = 10.toBigInteger())
            assertEquals("matched", a.reports.compare(correct)["status"])
            assertEquals("mismatch", a.reports.compare(correct.copy(cacheWrite1hTokens = 20.toBigInteger()))["status"])
        }
    }

    @Test
    fun `HTTP model publication search and bill reads enforce their audience`() {
        PostgresFixture.dml().use { pg ->
            val a = Accounts(pg)
            val http = MockMvcBuilders.standaloneSetup(a.catalog,
                CatalogDirectoryController(a.credentials, ModelDirectory(pg.db, pg.tx, PricingQuery(pg.db))),
                BillingController(a.credentials, a.reports, a.statements, a.ledger), TeamBillingController(a.credentials, a.reports)).pageApi(pg.mapper).build()
            val publication = """{"modelId":"type","endpoints":[{"endpointId":"A"}],"guestVisible":true}"""
            val saved = http.perform(put("/admin/catalog/publications/studio/chat").contentType("application/json")
                .with { it.asTestOperator() }.content(publication)).andReturn().response
            assertTrue(saved.pageResult(pg.mapper)["data"].isNull)
            val page = http.perform(get("/catalog/models").param("q", "studio").param("size", "1")).andReturn().response
            assertEquals("studio/chat", page.pageResult(pg.mapper)["data"]["items"][0]["publicModel"].asString())
            val detail = http.perform(get("/catalog/models/studio/chat")).andReturn().response
            detail.pageResult(pg.mapper)
            http.perform(get("/admin/billing/pending")).andReturn().response.pageResult(pg.mapper,401)
            http.perform(get("/account/teams/{id}/billing/statement", a.team)
                .param("from", a.accepted.toString()).param("to", a.accepted.plusSeconds(1).toString())).andReturn().response.pageResult(pg.mapper,401)
        }
    }

    @Test
    fun `two Control transactions can receive delivery and usage in either order and a conflicting replay retains evidence`() {
        PostgresFixture.open().use { pg ->
            val a = Accounts(pg)
            val request = "shared"
            val finish = a.finish(request, "once", "B", 0, 1000000, 0)
            val outcome = a.outcome(request, "once")
            val gate = CyclicBarrier(2)
            Executors.newFixedThreadPool(2).use { pool ->
                val work = listOf(finish, outcome).map { event ->
                    pool.submit {
                        gate.await(5, TimeUnit.SECONDS)
                        a.events.accept(event)
                    }
                }
                work.forEach { it.get(15, TimeUnit.SECONDS) }
            }
            assertEquals("priced", a.reports.request(request)["sale_status"])
            val conflicting = a.finish(request, "once", "B", 0, 2000000, 0)
            a.events.accept(conflicting)
            a.ledger.recheck(request)
            val result = pg.mapper.valueToTree<tools.jackson.databind.JsonNode>(a.reports.request(request))
            assertEquals("conflicting_records", result["sale_status"].asString())
            assertEquals("conflicting_records", result["attempts"][0]["usage_status"].asString())
            assertMoney("4", result["attempts"][0]["purchase_amount"].decimalValue())
            assertEquals(3, result["evidence"].size())
            assertEquals(2, a.reports.pending(10, 0).size)
            val privateTeam = UUID.randomUUID()
            a.events.accept(outcome.deepCopy().put("teamId", privateTeam.toString()))
            assertEquals(UUID(0, 0), a.reports.request(request)["team_id"])
            val future = a.accepted.plus(Duration.ofDays(3))
            pg.partitions().evidence(future.atZone(java.time.ZoneOffset.UTC).toLocalDate())
            val expiredJournal = BillingEvidenceJournal(pg.mapper, clock = java.time.Clock.fixed(future,java.time.ZoneOffset.UTC))
            val afterExpiry = pg.mapper.valueToTree<tools.jackson.databind.JsonNode>(
                BillingReportQuery(pg.db,pg.tx,pg.mapper,expiredJournal).request(request))
            assertTrue(afterExpiry["evidenceExpired"].asBoolean())
            assertTrue(afterExpiry["evidence"].isEmpty)
            assertMoney("4", afterExpiry.at("/attempts/0/purchase_amount").decimalValue())
            val conflict = afterExpiry.at("/attempts/0/receiptReview/finish/conflict")
            assertEquals(64,conflict["conflictingFingerprint"].asString().length)
            assertNotEquals(conflict["firstFingerprint"],conflict["conflictingFingerprint"])
            assertEquals(setOf("reconciliation.cacheMissTokens","reconciliation.inputTokens","reconciliation.totalTokens"),
                conflict["differences"].propertyNames().toSet())
            assertEquals(1000000,conflict.at("/differences/reconciliation.cacheMissTokens/first").asInt())
            assertEquals(2000000,conflict.at("/differences/reconciliation.cacheMissTokens/conflicting").asInt())
            assertEquals(privateTeam.toString(),afterExpiry.at("/outcomeConflict/differences/teamId/conflicting").asString())
            assertThrows(ResponseStatusException::class.java) { a.reports.requireMember(UUID.randomUUID(), privateTeam) }
        }
    }

    @Test
    fun `local reader retries a failed ledger transaction at the newline even beyond the diagnostic line limit`(@TempDir root: Path) {
        PostgresFixture.open().use { pg ->
            val a = Accounts(pg)
            val file = Files.createDirectories(root.resolve("protocol/pod-1")).resolve("billing.jsonl")
            val finish = a.finish("local", "one", "B", 0, 1000000, 0).put("extension", "x".repeat(280000))
            Files.write(file, pg.mapper.writeValueAsBytes(finish))
            val reader = LocalLogService(pg.mapper, LocalLogSettings(root.toString(), Duration.ofSeconds(2), 100, DataSize.ofMegabytes(1)), a.events::acceptBatch)
            try {
                reader.poll()
                assertTrue(a.reports.pending(10, 0).isEmpty())
                pg.db.execute("ALTER TABLE billing_request ADD CONSTRAINT fixture_reject CHECK (request_id<>'local')")
                Files.writeString(file, "\n", APPEND)
                reader.poll()
                assertTrue(reader.status.retrying)
                pg.db.execute("ALTER TABLE billing_request DROP CONSTRAINT fixture_reject")
                reader.poll()
                assertFalse(reader.status.retrying)
                a.events.accept(a.outcome("local", "one"))
                assertEquals("priced", a.reports.request("local")["sale_status"])
                assertEquals(1, pg.db.queryForObject("SELECT count(*) FROM billing_attempt", Int::class.java))
            } finally {
                reader.stop()
            }
        }
    }

    @Test
    fun `a rejected local billing line fences its own file until repaired and replay is idempotent`(@TempDir root: Path) {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val a = Accounts(pg)
            val dir = Files.createDirectories(root.resolve("protocol/a"))
            val file = dir.resolve("billing-3.jsonl")
            val other = dir.resolve("billing.jsonl")
            fun row(id: String) = a.finish(id, "one", "B", 0, 12, 0)
            val first = row("first")
            val repair = row("repair")
            val last = row("last")
            val rejected = repair.deepCopy().put("event", "unsupported_type")
            Files.writeString(file, "$first\r\n$rejected")
            val local = LocalLogService(pg.mapper, LocalLogSettings(root.toString(), Duration.ofSeconds(2), 100, DataSize.ofMegabytes(1)), a.events::acceptBatch)
            fun booked() = pg.db.queryForList("SELECT request_id FROM billing_attempt ORDER BY request_id", String::class.java)
            try {
                local.poll()
                assertEquals(listOf("first"), booked())
                Files.writeString(file, "\n$last\n", APPEND)
                Files.writeString(other, "${row("other")}\n")
                repeat(2) { local.poll() }
                assertTrue(local.status.retrying)
                assertEquals(listOf("first", "other"), booked())
                Files.writeString(file, "$first\r\n{bad JSON}\n$last\n")
                local.poll()
                assertTrue(local.status.retrying)
                assertEquals(listOf("first", "other"), booked())
                Files.writeString(file, "$first\r\n$repair\n$last\n$repair\n")
                local.poll()
                assertFalse(local.status.retrying)
                assertEquals(listOf("first", "last", "other", "repair"), booked())
                assertEquals(4, pg.db.queryForObject("SELECT count(*) FROM billing_evidence", Int::class.java))
            } finally {
                local.stop()
            }
        }
    }

    @Test
    fun `uncommitted attempts have procurement costs only and incomplete evidence waits for review`() {
        PostgresFixture.dml().use { pg ->
            val a = Accounts(pg)
            val failed = a.finish("failure", "one", "A", 0, 1000000, 0)
            a.events.accept(failed)
            a.events.accept(a.outcome("failure", "one", "undelivered"))
            val state = a.reports.request("failure")
            assertEquals("not_billable", state["sale_status"])
            assertMoney("-1", state["sale_amount"] as BigDecimal)
            a.events.accept(a.outcome("uncertain", "two", "unknown"))
            assertEquals("unknown_delivery", a.reports.request("uncertain")["sale_status"])
            a.events.accept(a.finish("partial", "three", "B", 0, 4, 0).put("usageFinal", false))
            a.events.accept(a.outcome("partial", "three"))
            assertEquals("missing_usage", a.reports.request("partial")["sale_status"])
            a.events.accept(a.finish("misconfigured", "four", "B", 0, 4, 0).put("providerId", "other"))
            a.events.accept(a.outcome("misconfigured", "four"))
            assertEquals("provider_mismatch", a.reports.request("misconfigured")["sale_status"])
        }
    }

    private fun assertMoney(expected: String, actual: BigDecimal) {
        assertEquals(0, expected.toBigDecimal().compareTo(actual), "$expected vs $actual")
    }

    private fun assertText(expected: String, actual: JsonNode) {
        assertTrue(actual.isString)
        assertEquals(expected, actual.stringValue())
    }

    @Test fun `unreported counters stay pending and cost plus uses zero for unconfigured purchase units`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val a = Accounts(pg)
            val rate = a.prices.card("buy", CardVersion("CNY", Rates(cacheHit = BigDecimal.ZERO, cacheMiss = BigDecimal.ONE,
                output = BigDecimal("-1.0"), native = mapOf("audioInput" to BigDecimal("-1"), "audioOutput" to BigDecimal.ZERO))))
            val at = rate.effectiveAt
            fun finish(id: String, hit: Long, miss: Long, output: Long) =
                a.finish(id, "one", "A", hit, miss, output).put("startedAt", at.toString())
            fun outcome(id: String) = a.outcome(id, "one").put("startedAt", at.toString())
            fun stored(id: String) = pg.db.queryForObject("""SELECT concat_ws('|',a.cache_hit,a.cache_miss,a.output_tokens,
                r.sale_amount::float8,a.purchase_amount::float8) FROM billing_request r JOIN billing_attempt a USING(request_id)
                WHERE r.request_id=?""", String::class.java, id)

            val history = a.prices.history("cards","buy").first()
            val rates = history["rates"] as Rates
            assertMoney("-1", history["output"] as BigDecimal)
            assertMoney("-1", rates.output!!)
            assertEquals(mapOf("audioOutput" to BigDecimal.ZERO), rates.native)
            assertEquals("-1|0", pg.db.queryForObject("""SELECT output::float8||'|'||cache_hit::float8 FROM pricing_card_version
                WHERE version_id=?""", String::class.java, rate.versionId))
            val unknown = "awaiting-provider"
            val zero = finish(unknown, 0, 0, 0)
            val start = zero.deepCopy().put("event","attempt_started").put("timestamp",at.toString())
            start.remove(listOf("startedAt","usageFinal","reconciliation"))
            a.events.accept(start)
            a.events.accept(outcome(unknown))
            assertEquals("-1|-1|-1|-1|-1", stored(unknown))
            val pending = pg.mapper.valueToTree<tools.jackson.databind.JsonNode>(a.reports.request(unknown))
            assertEquals(-1, pending.path("sale_amount").intValue())
            assertEquals(-1, pending.at("/attempts/0/output_tokens").intValue())
            val statement = SupplierStatement("A", at, at.plusSeconds(1), outputTokens = BigInteger.ZERO)
            assertEquals("pending", a.reports.compare(statement)["status"])
            repeat(2) { a.events.accept(zero) }
            a.ledger.recheck(unknown)
            assertEquals("0|0|0|0|0", stored(unknown))
            val settled = pg.mapper.valueToTree<tools.jackson.databind.JsonNode>(a.reports.request(unknown))
            assertEquals(0, settled.path("sale_amount").decimalValue().signum())
            assertEquals(0, settled.at("/attempts/0/output_tokens").intValue())
            assertEquals(-1, settled.at("/attempts/0/purchase_quote/baseRates/output").intValue())
            assertEquals(0, settled.at("/attempts/0/purchase_quote/baseRates/cacheHit").decimalValue().signum())
            assertEquals("matched", a.reports.compare(statement)["status"])

            val missingRate = "missing-output-rate"
            a.events.accept(finish(missingRate, 0, 0, 7))
            a.events.accept(outcome(missingRate))
            assertEquals("priced", a.reports.request(missingRate)["sale_status"])
            assertEquals("0|0|7|0|0", stored(missingRate))
            val defaulted = pg.mapper.valueToTree<tools.jackson.databind.JsonNode>(a.reports.request(missingRate))
            assertTrue(defaulted.at("/attempts/0/purchase_quote/lines/output/defaulted").booleanValue())
            val free = "free-cache"
            a.events.accept(finish(free, 9, 0, 0))
            a.events.accept(outcome(free))
            assertEquals("9|0|0|0|0", stored(free))
            assertEquals("priced", a.reports.request(free)["sale_status"])
            val paid = "paid-input"
            a.events.accept(finish(paid, 0, 1_000_000, 0))
            a.events.accept(outcome(paid))
            assertEquals("0|1000000|0|0.24|1", stored(paid))
            val totals = pg.db.operatingAmounts(at,at.plusSeconds(1)).single()
            assertMoney("1", totals["cost"] as BigDecimal)
            assertMoney("0.24", totals["revenue"] as BigDecimal)
        }
    }

    @Test fun `malformed usage and provider extensions stay in the expiring raw archive`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val account = Accounts(pg)
            val id = "unsupported-meter"
            val finish = account.finish(id,"one","B",0,32,2)
            finish.putArray("reconciliation").add("opaque metering".repeat(2048))
            val rawPrice = BigDecimal("0.12345678900000000000000017")
            finish.put("reportedPrice",rawPrice)
            val outcome = account.outcome(id,"one")
            outcome.putObject("affinity").put("api","openai-chat").put("businessId","demo").put("extension","raw")
            account.events.accept(finish)
            account.events.accept(outcome)
            val row = pg.db.queryForMap("""SELECT a.usage_status, jsonb_exists(a.finish_fact,'reconciliation') AS raw_meter,
                b.outcome_fact->'affinity' AS affinity FROM billing_request b JOIN billing_attempt a USING(request_id)
                WHERE b.request_id=?""",id)
            assertEquals("unknown",row["usage_status"])
            assertEquals(false,row["raw_meter"])
            assertEquals(pg.mapper.readTree("""{"api":"openai-chat","businessId":"demo"}"""),pg.mapper.readTree(row["affinity"].toString()))
            val raw = account.reports.request(id)["evidence"] as List<*>
            val records = raw.filterIsInstance<tools.jackson.databind.JsonNode>()
            assertEquals(rawPrice,records.single { it.has("reportedPrice") }["reportedPrice"].decimalValue())
            assertTrue(raw.contains(finish))
            assertTrue(raw.contains(outcome))
        }
    }

    @Test fun `archived accounting identities stay reserved across replays and leave operational reports`() {
        PostgresFixture.dml().use { pg ->
            val a = Accounts(pg)
            val id = "archived-request"
            val finish = a.finish(id, "one", "A", 0, 1_000_000, 0)
            a.events.accept(finish)
            a.events.accept(a.outcome(id, "one"))
            val from = a.accepted.minusSeconds(1)
            val to = a.accepted.plusSeconds(1)
            val supplier = SupplierStatement("A", from, to, currency = "CNY", amount = BigDecimal("4"))
            a.ledger.adjust(id, UUID.randomUUID(), Adjustment("CNY", BigDecimal.ONE, "customer correction"), pg.financeActor)
            a.ledger.adjust(id, UUID.randomUUID(), Adjustment("CNY", BigDecimal.ONE, "supplier correction", "one"), pg.financeActor)
            pg.db.update("UPDATE billing_adjustment SET deleted=true WHERE request_id=?", id)
            assertEquals("matched", a.reports.compare(supplier)["status"])
            assertMoney("0", a.reports.teamRequests(a.team, from, to, 10, 0).single()["adjustment"] as BigDecimal)
            assertEquals(emptyList<Any>(), a.reports.request(id)["adjustments"])

            pg.db.update("UPDATE billing_evidence SET deleted=true WHERE request_id=? AND event='attempt_finished'", id)
            assertTrue(a.events.accept(finish))
            a.ledger.recheck(id)
            assertEquals(1, (a.reports.request(id)["evidence"] as List<*>).size)
            a.statements.recordSupplier("invoice", supplier, pg.financeActor)
            pg.db.update("UPDATE billing_supplier_statement SET deleted=true WHERE endpoint_id='A' AND reference='invoice'")
            a.statements.recordSupplier("invoice", supplier, pg.financeActor)
            assertEquals(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException::class.java) { a.reports.supplier("A", "invoice") }.statusCode)

            pg.db.update("UPDATE billing_request SET deleted=true WHERE request_id=?", id)
            assertTrue(a.events.accept(a.finish(id, "late", "A", 0, 1_000_000, 0)))
            assertEquals(1, pg.db.queryForObject("SELECT count(*) FROM billing_attempt WHERE request_id=?", Int::class.java, id))
            assertEquals("no_records", a.reports.compare(supplier)["status"])
            assertEquals(emptyList<Any>(), a.reports.statement(a.team, from, to)["totals"])
            assertTrue(a.reports.teamRequests(a.team, from, to, 10, 0).isEmpty())
            assertEquals(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException::class.java) { a.ledger.recheck(id) }.statusCode)
        }
    }

    @Test fun `an existing login loses access to its team bill as soon as its membership is archived`() {
        PostgresFixture.dml().use { pg ->
            val a = Accounts(pg)
            val user = UUID.randomUUID()
            val password = UUID.randomUUID().toString()
            pg.db.update("INSERT INTO account_user(id,login,password_hash) VALUES (?,'finance',?)", user, a.fixture.passwords.hashPassword(password))
            pg.db.update("INSERT INTO account_member(user_id,team_id) VALUES (?,?)", user, a.team)
            val request = MockHttpServletRequest().apply { addHeader("Authorization", "Bearer " + a.credentials.login("finance", password)) }
            val controller = TeamBillingController(a.credentials, a.reports)
            val to = a.accepted.plusSeconds(60)
            assertEquals(emptyList<Any>(), controller.statement(request, a.team, a.accepted, to)["totals"])
            pg.db.update("UPDATE account_member SET deleted=true WHERE user_id=? AND team_id=?", user, a.team)
            assertEquals(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException::class.java) {
                controller.requests(request, a.team, a.accepted, to, 10, 0)
            }.statusCode)
        }
    }
}
