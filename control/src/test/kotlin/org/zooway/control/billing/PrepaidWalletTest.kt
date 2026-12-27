package org.zooway.control.billing

import org.zooway.common.billing.WalletReservation
import org.zooway.common.observability.GatewayRequestId
import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.AccountFixture
import org.zooway.control.accounts.management.AccountAdministrationService
import org.zooway.control.billing.ledger.BillingEvidenceJournal
import org.zooway.control.billing.wallet.BillingAlertQuery
import org.zooway.control.billing.wallet.WalletFunding
import org.zooway.control.catalog.CatalogEndpoint
import org.zooway.control.catalog.CatalogFixture
import org.zooway.control.catalog.CatalogModel
import org.zooway.control.catalog.CatalogPublication
import org.zooway.control.catalog.PublishedEndpoint
import org.zooway.control.config.BillingAlertSettings
import org.zooway.control.pricing.CardVersion
import org.zooway.control.pricing.EndpointVersion
import org.zooway.control.pricing.PricingQuery
import org.zooway.control.pricing.Rates
import java.math.BigDecimal
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset.UTC
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import tools.jackson.core.JacksonException
import tools.jackson.databind.json.JsonMapper

internal class PrepaidWalletTest {
    private val history get() = org.zooway.control.http.HistoryWindow.require(Instant.now().minusSeconds(3600),Instant.now().plusSeconds(3600))
    @Test fun `a missing or foreign Key cannot become the billing owner of a media request`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val f = Fixture(pg)
            val other = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'other-team')", other)
            for (key in listOf(UUID.randomUUID(), pg.apiKey(other))) {
                val input = WalletReservation.Request(f.team, UUID.randomUUID().toString(), f.account.customer,
                    "dashscope-video", listOf("A"), f.account.accepted, "gateway-1", key)
                assertEquals(HttpStatus.UNAUTHORIZED, assertThrows(ResponseStatusException::class.java) { f.wallets.admission.reserve(input) }.statusCode)
                assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM billing_native_owner WHERE request_id=?", Int::class.java, input.requestId()))
            }
        }
    }

    @Test fun `a missing HTTP wallet decision cannot authorize postpaid dispatch`() {
        val mapper = JsonMapper.shared()
        for (json in listOf("{}", """{"prepaid":null}""")) {
            assertThrows(JacksonException::class.java) { mapper.readValue(json, WalletReservation.Grant::class.java) }
        }
        assertFalse(mapper.readValue("""{"prepaid":false}""", WalletReservation.Grant::class.java).prepaid())
    }

    private fun tryReserve(wallets: WalletFixture, request: WalletReservation.Request): Boolean = try {
        wallets.admission.reserve(request).prepaid()
    } catch (e: ResponseStatusException) {
        assertEquals(HttpStatus.PAYMENT_REQUIRED, e.statusCode)
        false
    }

    private class Fixture(private val pg: PostgresFixture) {
        val account = BillingLedgerTest.Accounts(pg)
        val team = account.team
        val wallets = WalletFixture(pg.db, pg.tx, PricingQuery(pg.db))
        val hold = BigDecimal("1.152")
        init {
            pg.db.update("UPDATE catalog_model SET context_window=1000000,max_output_tokens=100000 WHERE id='type'")
        }
        fun input(request: String = UUID.randomUUID().toString(), api: String = "openai-chat", limit: Long? = null, bytes: Long? = null) =
            WalletReservation.Request(team, request, account.customer, api, listOf("A","B"), account.accepted, "gateway-1", null, limit, bytes)
        fun enable(balance: BigDecimal = hold) {
            wallets.funding.configure(team, "PREPAID", "CNY")
            val ref = UUID.randomUUID()
            repeat(2) { wallets.funding.fund(team, ref, WalletFunding("CNY", balance, "bank transfer"), pg.financeActor) }
        }
        fun balance(book: BigDecimal, frozen: BigDecimal) {
            val view = wallets.query.view(team)
            assertEquals(0, book.compareTo(view.balance))
            assertEquals(0, frozen.compareTo(view.reserved))
            assertEquals(0, (book - frozen).compareTo(view.available))
        }
    }

    @Test fun webSearchHoldsOneCallAndBooksOnlyReturnedResults() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val f = Fixture(pg)
            val a = f.account
            f.enable(BigDecimal.TEN)
            pg.db.update("""UPDATE catalog_endpoint SET protocols=ARRAY['openai-responses'],
                approved_protocols=ARRAY['openai-responses'] WHERE id IN ('A','B')""")
            fun now() = pg.db.queryForObject("SELECT clock_timestamp()", Timestamp::class.java)!!.toInstant()
            fun request(id: String, at: Instant, search: Boolean) = WalletReservation.Request(
                f.team, id, a.customer, "openai-responses", listOf("A","B"), at, "gateway-1", null, null, null, null, null, search)
            val missing = assertThrows(ResponseStatusException::class.java) {
                f.wallets.admission.reserve(request(UUID.randomUUID().toString(), now(), true))
            }
            assertTrue(missing.reason!!.contains("searchCall"))
            a.prices.card("buy", CardVersion("CNY", Rates(BigDecimal.ONE, BigDecimal("4"), BigDecimal("8"),
                native = mapOf("searchCall" to BigDecimal("0.004")))))
            val at = now()
            val image = UUID.randomUUID().toString()
            assertEquals(0, f.hold.compareTo(f.wallets.admission.reserve(request(image, at, false)).amount()))
            assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException::class.java) {
                f.wallets.admission.reserve(request(image, at, true))
            }.statusCode)
            f.wallets.admission.releaseUndispatched(f.team, image)
            // Each search costs 0.004 × 1.2 × 0.2. A second search fits if the answer costs less than the hold.
            val unit = BigDecimal("0.00096")
            val reserved = f.hold + unit
            var balance = BigDecimal.TEN
            for (count in 0..2) {
                val id = UUID.randomUUID().toString()
                val input = request(id, at, true).withOutputLimit(100000).withRateEstimate(1100000)
                repeat(2) { assertEquals(0, reserved.compareTo(f.wallets.admission.reserve(input).amount())) }
                f.balance(balance, reserved)
                val finish = a.finish(id, "one", "B", 0, 100, 50).put("startedAt", at.toString())
                finish.withObjectProperty("reconciliation").put("searchCalls", count)
                val outcome = a.outcome(id, "one").put("startedAt", at.toString()).put("dispatched", true)
                repeat(2) { a.events.accept(finish); a.events.accept(outcome) }
                a.ledger.recheck(id)
                val bill = pg.mapper.valueToTree<tools.jackson.databind.JsonNode>(a.reports.request(id))
                val search = bill.at("/sale_quote/lines/searchCall")
                assertEquals("PER_CALL", search.path("unit").asString())
                assertEquals(count, search.path("quantity").asInt(-1))
                assertEquals(0, (unit * count.toBigDecimal()).compareTo(search.path("amount").decimalValue()))
                assertEquals(0, (BigDecimal("0.004") * count.toBigDecimal()).compareTo(
                    bill.at("/attempts/0/purchase_quote/lines/searchCall/amount").decimalValue()))
                val amount = BigDecimal("0.000192") + unit * count.toBigDecimal()
                assertEquals(0, amount.compareTo(bill["sale_amount"].decimalValue()))
                balance -= amount
                f.balance(balance, BigDecimal.ZERO)
            }
            val id = UUID.randomUUID().toString()
            f.wallets.admission.reserve(request(id, at, true))
            val full = a.finish(id, "one", "A", 0, 1000000, 100000).put("startedAt", at.toString())
            full.withObjectProperty("reconciliation").put("searchCalls", 2)
            a.events.accept(full)
            a.events.accept(a.outcome(id, "one").put("startedAt", at.toString()).put("dispatched", true))
            assertEquals("wallet_above_reservation", a.reports.request(id)["sale_status"])
            f.balance(balance, reserved)
        }
    }

    @Test fun `one prepaid debit survives a change of terms and only the delivered web search reaches the receipt`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val f = Fixture(pg)
            val a = f.account
            f.enable(BigDecimal.TEN)
            val key = pg.apiKey(f.team)
            val owner = pg.db.queryForObject("SELECT user_id FROM account_api_key WHERE id=?", UUID::class.java, key)!!
            val id = UUID.randomUUID().toString()
            pg.db.update("""UPDATE catalog_endpoint SET protocols=ARRAY['openai-responses'],
                approved_protocols=ARRAY['openai-responses'] WHERE id IN ('A','B')""")
            a.prices.card("buy", CardVersion("CNY", Rates(BigDecimal.ONE, BigDecimal("4"), BigDecimal("8"),
                native = mapOf("searchCall" to BigDecimal("0.004")))))
            val at = pg.db.queryForObject("SELECT clock_timestamp()", Timestamp::class.java)!!.toInstant()
            val input = WalletReservation.Request(f.team, id, a.customer, "openai-responses", listOf("A","B"),
                at, "gateway-1", key, null, null, null, null, true)
            f.wallets.admission.reserve(input)
            f.wallets.funding.configure(f.team, "POSTPAID")
            fun receipt() = a.reports.receipt(owner, f.team, id)
            assertEquals("PREPAID", receipt()["billingMode"])
            assertEquals("-1", receipt()["debitedAmount"])
            val first = a.finish(id, "first", "A", 2, 20, 8).put("api", "responses").put("startedAt", at.toString())
            val second = a.finish(id, "second", "B", 0, 100, 50).put("api", "responses").put("startedAt", at.toString())
            first.withObjectProperty("reconciliation").put("searchCalls", 2)
            second.withObjectProperty("reconciliation").put("searchCalls", 1)
            val outcome = a.outcome(id, "second").put("api", "responses").put("keyId", key.toString())
                .put("startedAt", at.toString()).put("attemptCount", 2).put("dispatched", true)
            a.events.accept(first)
            a.events.accept(outcome)
            assertEquals("-1", receipt()["saleAmount"])
            assertEquals("-1", receipt()["debitedAmount"])
            repeat(2) { a.events.accept(second) }
            val paid = receipt()
            assertEquals("PREPAID", paid["billingMode"])
            assertEquals(true, paid["delivered"])
            assertEquals("settled", paid["holdState"])
            assertEquals("CNY", paid["debitedCurrency"])
            val amount = BigDecimal("0.001152")
            for (field in listOf("saleAmount", "debitedAmount")) assertEquals(0, amount.compareTo((paid[field] as String).toBigDecimal()))
            val lines = pg.mapper.valueToTree<tools.jackson.databind.JsonNode>(paid["nativeLines"])
            assertEquals(setOf("searchCall"), lines.propertyNames().toSet())
            val line = lines.path("searchCall")
            assertEquals(setOf("quantity","unit","amount"), line.propertyNames().toSet())
            assertTrue(line.path("quantity").isString && line.path("amount").isString)
            assertEquals("1", line.path("quantity").asString())
            assertEquals("PER_CALL", line.path("unit").asString())
            assertEquals(0, BigDecimal("0.00096").compareTo(line.path("amount").asString().toBigDecimal()))
            f.balance(BigDecimal.TEN - amount, BigDecimal.ZERO)
            assertEquals(paid, receipt())
        }
    }

    @Test fun mixedChatReservesLargestQuoteOnceAndSettlesOnlyTheDeliveredAttempt() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val f = Fixture(pg)
            val account = f.account
            val catalog = CatalogFixture(pg.db, pg.tx)
            val pricing = PricingQuery(pg.db)
            val protocol = "openai-chat"
            val model = account.customer
            f.enable(BigDecimal.TEN)
            catalog.publications.save(model, CatalogPublication(active = false))
            catalog.items.model("type", CatalogModel(inputModalities = setOf("text"), outputModalities = setOf("text")))
            catalog.items.model("backup", CatalogModel("vendor", "Alternate", "chat", contextWindow = 2048,
                maxOutputTokens = 256, inputModalities = setOf("text"), outputModalities = setOf("text")))
            catalog.items.endpoint("C", CatalogEndpoint("provider", "backup", setOf(protocol)))
            pg.db.update("UPDATE catalog_endpoint SET validation_status='passed',approved_protocols=protocols WHERE id='C'")
            val order = listOf("A", "C")
            catalog.publications.save(model, CatalogPublication(active = true, allowMixedModels = true,
                endpoints = order.map { PublishedEndpoint(it) }, apiEndpoints = mapOf(protocol to order)),
                expectedRevision = catalog.publicationQuery.revision())
            val revision = catalog.publicationQuery.revision()
            fun now() = pg.db.queryForObject("SELECT clock_timestamp()", Timestamp::class.java)!!.toInstant()
            assertThrows(ResponseStatusException::class.java) {
                pricing.prepaidChatQuote(f.team, model, protocol, order, now(), 64L, 286L, catalogRevision = revision)
            }
            account.prices.endpoint("C", "PURCHASE", EndpointVersion(cardId = "buy"))
            account.prices.endpoint("C", "SALE", EndpointVersion("COST_PLUS", currency = "CNY", multiplier = "2.4".toBigDecimal()))
            val at = now()
            fun quote(ids: List<String>, bytes: Long) =
                pricing.prepaidChatQuote(f.team, model, protocol, ids, at, null, bytes, catalogRevision = revision)
            assertEquals(quote(order, 286L), quote(order.reversed(), 286L))
            assertEquals(256L, quote(order, 286L).maxOutputTokens)
            assertEquals(20L, quote(order, 1900L).maxOutputTokens)
            assertThrows(ResponseStatusException::class.java) { quote(order, 1920L) }
            val id = UUID.randomUUID().toString()
            fun request(version: Long = revision, ids: List<String> = order, bytes: Long? = 286L, limit: Long = 64L) =
                WalletReservation.Request(f.team, id, model, protocol, ids, at, "gateway-1", null, limit, bytes, null, null, false, version)
            val expected = BigDecimal("0.00104064")
            repeat(2) {
                val grant = f.wallets.admission.reserve(request())
                assertEquals(0, expected.compareTo(grant.amount()))
                assertEquals(64L, grant.maxOutputTokens())
            }
            f.balance(BigDecimal.TEN, expected)
            for (changed in listOf(request(bytes = null), request(bytes = 287L), request(limit = 65L),
                    request(ids = order + "B"), request(version = revision + 1))) {
                assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException::class.java) {
                    f.wallets.admission.reserve(changed)
                }.statusCode)
            }
            catalog.publications.save(model, CatalogPublication(guestVisible = false))
            assertThrows(ResponseStatusException::class.java) { quote(order, 286L) }
            assertEquals(0, expected.compareTo(f.wallets.admission.reserve(request()).amount()))
            val first = account.finish(id, "first", "A", 2, 20, 8).put("startedAt", at.toString())
            val second = account.finish(id, "second", "C", 0, 100, 50).put("startedAt", at.toString())
            val outcome = account.outcome(id, "second").put("startedAt", at.toString()).put("attemptCount", 2).put("dispatched", true)
            for (event in listOf(first, outcome, second, second, outcome)) account.events.accept(event)
            f.balance(BigDecimal.TEN - BigDecimal("0.000384"), BigDecimal.ZERO)
            assertEquals(2, pg.db.queryForObject("SELECT count(*) FROM billing_attempt WHERE request_id=? AND purchase_status='priced'",
                Int::class.java, id))
            assertEquals(1, pg.db.queryForObject("SELECT count(*) FROM billing_wallet_entry WHERE request_id=? AND kind='sale'",
                Int::class.java, id))
        }
    }

    @Test fun chatInputEstimateFreezesOnceAcrossCandidates() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val f = Fixture(pg)
            val funds = BigDecimal("0.001")
            f.enable(funds)
            // TPM covers two attempts of 414 + 64. The wallet funds just one at 0.96 / 1.92 per million.
            val request = f.input(limit = 64, bytes = 286).withRateEstimate(956L)
            val expected = BigDecimal("0.00052032")
            repeat(2) {
                val grant = f.wallets.admission.reserve(request)
                assertEquals(0, expected.compareTo(grant.amount()))
                assertEquals(64L, grant.maxOutputTokens())
            }
            assertEquals(414L, pg.db.queryForObject("SELECT hold_max_input_tokens FROM billing_request WHERE request_id=?",
                Long::class.java, request.requestId()))
            for (bytes in listOf(800L, null)) {
                val changed = f.input(request.requestId(), limit = 64, bytes = bytes)
                assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException::class.java) {
                    f.wallets.admission.reserve(changed)
                }.statusCode)
            }
            assertFalse(tryReserve(f.wallets, f.input(limit = 64)))
            f.balance(funds, expected)
        }
    }

    @Test fun `replaying a short reservation cannot enlarge its funded output limit`() {
        PostgresFixture.dml().use { pg ->
            val f = Fixture(pg)
            f.enable()
            val id = UUID.randomUUID().toString()
            val grant = f.wallets.admission.reserve(f.input(id, limit = 16))
            assertEquals(16L, grant.maxOutputTokens())
            assertTrue(grant.amount() < f.hold)
            val replay = WalletFixture(pg.db, pg.tx, PricingQuery(pg.db)).admission.reserve(f.input(id))
            assertEquals(16L, replay.maxOutputTokens())
            assertEquals(0, grant.amount().compareTo(replay.amount()))
            f.balance(f.hold, grant.amount())
        }
    }

    @Test fun `a late receipt settles once after the original daily evidence partition expires`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val f = Fixture(pg)
            f.enable()
            val today = LocalDate.now(UTC)
            val origin = today.atStartOfDay(UTC).toInstant().minusSeconds(1)
            val id = GatewayRequestId.create(origin)
            f.wallets.admission.reserve(f.input(id))
            val outcome = f.account.outcome(id,"one").put("dispatched",true)
                .put("timestamp",origin.plusSeconds(2).toString())
            repeat(2) { assertTrue(f.account.events.accept(outcome)) }
            val day = pg.db.queryForObject("SELECT evidence_day FROM billing_evidence WHERE request_id=?", LocalDate::class.java,id)
            assertEquals(today.minusDays(1),day)
            val future = today.plusDays(2)
            pg.partitions().evidence(future)
            assertNull(pg.db.queryForObject("SELECT to_regclass(?)::text", String::class.java,
                "billing_evidence_d_" + day!!.format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE)))
            val journal = BillingEvidenceJournal(pg.mapper,clock = Clock.fixed(future.atStartOfDay(UTC).toInstant(),UTC))
            val ledger = billingLedger(pg.db,pg.tx,pg.mapper,PricingQuery(pg.db),journal)
            val events = pg.billingEvents(ledger)
            val finish = f.account.finish(id,"one","B",0,100,50)
            repeat(2) { assertTrue(events.accept(finish)); assertTrue(events.accept(outcome)) }
            ledger.recheck(id)
            assertEquals(0,pg.db.queryForObject("SELECT count(*) FROM billing_evidence WHERE request_id=?",Int::class.java,id))
            val bill = pg.db.queryForMap("SELECT sale_amount,hold_state FROM billing_request WHERE request_id=?",id)
            val price = BigDecimal("0.000192")
            assertEquals("settled",bill["hold_state"])
            assertEquals(0,price.compareTo(bill["sale_amount"] as BigDecimal))
            val debits = pg.db.queryForList("SELECT amount FROM billing_wallet_entry WHERE request_id=?",BigDecimal::class.java,id)
            assertEquals(0,price.negate().compareTo(debits.single()))
            f.balance(f.hold-price,BigDecimal.ZERO)
        }
    }

    @Test fun `unfunded bills stay out of reservations and authorization does not assign the delivered sale`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val f = Fixture(pg)
            f.enable()
            pg.db.update("""INSERT INTO billing_request(request_id,first_seen_at,team_id,public_model)
                VALUES ('no-hold',now(),?,'delivered-model')""", f.team)
            val funded = f.input()
            f.wallets.admission.reserve(funded)
            val reservation = f.wallets.history.reservations(f.team, null, 50, 0,history).single()
            assertEquals(funded.requestId(), reservation["request_id"])
            assertEquals(funded.publicModel(), reservation["public_model"])
            val row = pg.db.queryForMap("""SELECT team_id,public_model,hold_team_id,hold_public_model,hold_amount
                FROM billing_request WHERE request_id=?""", funded.requestId())
            assertEquals(UUID(0,0), row["team_id"])
            assertEquals("", row["public_model"])
            assertEquals(f.team, row["hold_team_id"])
            assertEquals(funded.publicModel(), row["hold_public_model"])
            assertEquals(0, f.hold.compareTo(row["hold_amount"] as BigDecimal))
            repeat(2) { f.wallets.admission.releaseUndispatched(f.team, funded.requestId()) }
            assertEquals("released", f.wallets.history.reservations(f.team, null, 50, 0,history).single()["state"])
            f.balance(f.hold, BigDecimal.ZERO)
        }
    }

    @Test fun `only funded admissions survive a two-node burst and replays cannot reopen a closed reservation`() {
        PostgresFixture.dml().use { pg ->
            val f = Fixture(pg)
            val other = WalletFixture(pg.db, pg.tx, PricingQuery(pg.db))
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, assertThrows(ResponseStatusException::class.java) {
                f.wallets.admission.reserve(f.input())
            }.statusCode)
            f.wallets.funding.configure(f.team, "POSTPAID")
            assertFalse(f.wallets.admission.reserve(f.input(api = "ark-video")).prepaid())
            f.enable()
            val reference = UUID.fromString(f.wallets.history.entries(f.team, 50, 0,history).single()["reference"] as String)
            val anotherTeam = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?, 'other company')", anotherTeam)
            f.wallets.funding.configure(anotherTeam, "PREPAID", "CNY")
            assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException::class.java) {
                f.wallets.funding.fund(anotherTeam, reference, WalletFunding("CNY", f.hold, "bank transfer"), pg.financeActor)
            }.statusCode)
            assertEquals(0, f.wallets.query.view(anotherTeam).available!!.signum())
            assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException::class.java) {
                f.wallets.admission.reserve(f.input(api = "openai-batch"))
            }.statusCode)
            val start = CountDownLatch(1)
            val inputs = List(16) { f.input() }
            val admitted = Executors.newFixedThreadPool(6).use { workers ->
                val futures = inputs.mapIndexed { i, request ->
                    val instance = if (i % 2 == 0) f.wallets else other
                    workers.submit<Boolean> {
                        start.await()
                        tryReserve(instance, request)
                    }
                }
                start.countDown()
                inputs.filterIndexed { i, _ -> futures[i].get(20, TimeUnit.SECONDS) }
            }
            val request = admitted.single()
            assertEquals(0, f.hold.compareTo(other.admission.reserve(request).amount()))
            f.balance(f.hold, f.hold)
            assertEquals(1, f.wallets.history.reservations(f.team, "held", 50, 0,history).size)
            val debit = WalletFunding("CNY", BigDecimal("-0.01"), "manual charge")
            assertThrows(ResponseStatusException::class.java) { f.wallets.funding.fund(f.team, UUID.randomUUID(), debit, pg.financeActor) }
            repeat(2) { other.admission.releaseUndispatched(f.team, request.requestId()) }
            assertThrows(ResponseStatusException::class.java) { f.wallets.admission.reserve(request) }
            f.balance(f.hold, BigDecimal.ZERO)
            assertEquals(1, f.wallets.history.entries(f.team, 50, 0,history).size)
        }
    }

    @Test fun `failover uses admission sale terms and late final usage spends once leaving other requests protected`() {
        PostgresFixture.dml().use { pg ->
            val f = Fixture(pg)
            val a = f.account
            val initial = f.hold * BigDecimal.TWO
            f.enable(initial)
            val request = f.input()
            val second = f.input()
            for (input in listOf(request, second)) f.wallets.admission.reserve(input)
            val r = request.requestId()
            a.events.accept(a.outcome(r, "b").put("dispatched", true).put("signal", "cancel"))
            f.balance(initial, initial)
            a.prices.card("buy", CardVersion("CNY", Rates(BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN)))
            val later = pg.db.queryForObject("SELECT clock_timestamp()", Timestamp::class.java)!!.toInstant()
            val first = a.finish(r, "a", "A", 0, 1000, 0)
            val last = a.finish(r, "b", "B", 0, 100, 50).put("startedAt", later.toString())
            a.events.accept(first)
            f.balance(initial, initial)
            repeat(2) { a.events.accept(last) }
            a.ledger.recheck(r)
            assertThrows(ResponseStatusException::class.java) { f.wallets.admission.reserve(request) }
            val charged = BigDecimal("0.000192")
            f.balance(initial - charged, f.hold)
            val sale = f.wallets.history.entries(f.team, 50, 0,history).single { it["kind"] == "sale" }
            assertEquals("SYSTEM", sale["operator_id"])
            val id = UUID.randomUUID()
            val credit = Adjustment("CNY", BigDecimal("-0.0001"), "discount correction")
            repeat(2) { a.ledger.adjust(r, id, credit, pg.financeActor) }
            f.balance(initial - charged - credit.amount, f.hold)
            a.ledger.adjust(r, UUID.randomUUID(), Adjustment("CNY", BigDecimal("1"), "supplier correction", "a"), pg.financeActor)
            val rejected = UUID.randomUUID()
            val failure = assertThrows(ResponseStatusException::class.java) {
                a.ledger.adjust(r, rejected, Adjustment("CNY", initial, "customer correction"), pg.financeActor)
            }
            assertEquals(HttpStatus.CONFLICT, failure.statusCode)
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM billing_adjustment WHERE id=?", Int::class.java, rejected))
            val entry = f.wallets.history.entries(f.team, 50, 0,history).single { it["kind"] == "adjustment" }
            assertEquals(id.toString(), entry["reference"])
            assertEquals(pg.financeActor.toString(), entry["operator_id"])
            assertEquals(pg.financeActor, pg.db.queryForObject("SELECT operator_id FROM billing_adjustment WHERE id=?", UUID::class.java, id))
            f.balance(initial - charged - credit.amount, f.hold)
        }
    }

    @Test fun `expiring a trial preserves prepaid terms and settles an admitted request exactly once`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val f = Fixture(pg)
            f.enable(BigDecimal.TEN)
            val request = f.input()
            assertTrue(f.wallets.admission.reserve(request).prepaid())
            val admin = AccountFixture(pg.db, pg.tx, existingWallets = f.wallets).administration
            admin.updateTeam(f.team, AccountAdministrationService.TeamExpiry(f.account.accepted))
            assertEquals(true, admin.team(f.team)["expired"])
            assertTrue(f.wallets.query.view(f.team).prepaid)
            f.balance(BigDecimal.TEN, f.hold)
            val id = request.requestId()
            val terminal = f.account.finish(id, "b", "B", 0, 100, 50)
            f.account.events.accept(f.account.outcome(id, "b").put("dispatched", true))
            repeat(2) { f.account.events.accept(terminal) }
            f.balance(BigDecimal.TEN - BigDecimal("0.000192"), BigDecimal.ZERO)
        }
    }

    @Test fun `each overdue request shows and releases only its own amount even on replay`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val f = Fixture(pg)
            f.enable(BigDecimal.TEN)
            val first = f.input(limit = 64, bytes = 286)
            val second = f.input()
            val small = BigDecimal("0.00052032")
            f.wallets.admission.reserve(first)
            f.wallets.admission.reserve(second)
            val alerts = BillingAlertQuery(pg.db, BillingAlertSettings(Duration.ofMinutes(10), Duration.ofMinutes(2)))
            val later = Instant.now().plusSeconds(601)
            fun overdue() = alerts.snapshot(10, 0, later).frozenTeams
            val both = overdue().single()
            assertEquals(first.requestId(), both["oldestRequestId"])
            assertEquals(0, small.compareTo(both["oldestHoldAmount"] as BigDecimal))
            assertEquals(0, (small + f.hold).compareTo(both["overdueAmount"] as BigDecimal))
            repeat(2) { f.wallets.admission.operatorRelease(f.team, first.requestId(), "verified first hold") }
            f.balance(BigDecimal.TEN, f.hold)
            assertEquals("released", f.account.reports.request(first.requestId())["hold_state"])
            val remaining = overdue().single()
            assertEquals(second.requestId(), remaining["oldestRequestId"])
            assertEquals(0, f.hold.compareTo(remaining["oldestHoldAmount"] as BigDecimal))
            assertEquals(0, f.hold.compareTo(remaining["overdueAmount"] as BigDecimal))
            f.wallets.admission.operatorRelease(f.team, second.requestId(), "verified second hold")
            f.balance(BigDecimal.TEN, BigDecimal.ZERO)
            assertTrue(overdue().isEmpty())
        }
    }

    @Test fun `switching to postpaid preserves earlier holds until each original request is resolved`() {
        PostgresFixture.dml().use { pg ->
            val f = Fixture(pg)
            f.enable(BigDecimal.TEN)
            val first = f.input()
            val second = f.input()
            f.wallets.admission.reserve(first)
            f.wallets.admission.reserve(second)
            f.wallets.funding.configure(f.team, "POSTPAID")
            assertFalse(f.wallets.admission.reserve(f.input(api = "ark-video")).prepaid())
            assertTrue(f.wallets.admission.reserve(first).prepaid())
            val alerts = BillingAlertQuery(pg.db, BillingAlertSettings(Duration.ofMinutes(10), Duration.ofMinutes(2)))
            assertTrue(alerts.snapshot(10, 0).frozenTeams.isEmpty())
            val firstAt = pg.db.queryForObject("SELECT hold_created_at FROM billing_request WHERE request_id=?",
                Timestamp::class.java, first.requestId())!!.toInstant()
            val mixed = alerts.snapshot(10, 0, firstAt.plusSeconds(600)).frozenTeams.single()
            assertEquals(0, f.hold.compareTo(mixed["overdueAmount"] as BigDecimal))
            assertEquals(0, f.hold.compareTo(mixed["oldestHoldAmount"] as BigDecimal))
            assertEquals(0, (f.hold * BigDecimal.TWO).compareTo(mixed["totalFrozen"] as BigDecimal))
            val later = Instant.now().plusSeconds(601)
            val row = alerts.snapshot(10, 0, later).frozenTeams.single()
            assertEquals(0, (f.hold * BigDecimal.TWO).compareTo(row["overdueAmount"] as BigDecimal))
            assertEquals(2L, row["requestCount"])
            assertEquals(first.requestId(), row["oldestRequestId"])
            assertThrows(ResponseStatusException::class.java) { f.wallets.funding.configure(f.team, "PREPAID", "USD") }
            assertEquals("POSTPAID", f.wallets.query.view(f.team).billingMode)
            repeat(2) { f.wallets.admission.releaseUndispatched(f.team, first.requestId()) }
            val id = second.requestId()
            val outcome = f.account.outcome(id, "b").put("dispatched", true)
            val terminal = f.account.finish(id, "b", "B", 0, 100, 50)
            f.account.events.accept(outcome)
            repeat(2) { f.account.events.accept(terminal) }
            assertTrue(alerts.snapshot(10, 0, later).frozenTeams.isEmpty())
            f.balance(BigDecimal.TEN - BigDecimal("0.000192"), BigDecimal.ZERO)
        }
    }

    @Test fun `duplicate concurrent admission shares one hold and contradictory non-dispatch proof cannot free it`() {
        PostgresFixture.dml().use { pg ->
            val f = Fixture(pg)
            val a = f.account
            f.enable()
            val input = f.input()
            val start = CountDownLatch(1)
            Executors.newFixedThreadPool(2).use { threads ->
                val other = WalletFixture(pg.db, pg.tx, PricingQuery(pg.db))
                val pending = listOf(f.wallets, other).map { node -> threads.submit<WalletReservation.Grant> {
                    start.await()
                    node.admission.reserve(input)
                } }
                start.countDown()
                pending.forEach { assertEquals(0, f.hold.compareTo(it.get(15, TimeUnit.SECONDS).amount())) }
            }
            f.balance(f.hold, f.hold)
            val id = input.requestId()
            a.events.accept(a.finish(id, "x", "B", 0, 10, 5))
            f.wallets.admission.releaseUndispatched(f.team, id)
            val outcome = a.outcome(id, "x", "undelivered").put("dispatched", false)
            repeat(2) { a.events.accept(outcome) }
            f.balance(f.hold, f.hold)
            val held = f.wallets.history.reservations(f.team, "review", 50, 0,history).single()
            assertEquals("wallet_dispatch_conflict", held["sale_status"])
            assertEquals("wallet_dispatch_conflict", held["reason"])
            assertThrows(ResponseStatusException::class.java) { f.wallets.admission.reserve(input) }
        }
    }

    @Test fun `evidence contradicting an earlier release goes to review without spending someone else's hold`() {
        PostgresFixture.dml().use { pg ->
            val f = Fixture(pg)
            val a = f.account
            f.enable()
            val input = f.input()
            val id = input.requestId()
            f.wallets.admission.reserve(input)
            a.events.accept(a.outcome(id, "x", "undelivered").put("dispatched", false))
            f.wallets.admission.reserve(f.input())
            a.events.accept(a.finish(id, "x", "A", 1, 2, 3))
            a.ledger.recheck(id)
            val original = f.wallets.history.reservations(f.team, "released", 50, 0,history).single()
            assertEquals("not_dispatched", original["reason"])
            assertEquals("wallet_dispatch_conflict", original["sale_status"])
            f.balance(f.hold, f.hold)
        }
    }

    @Test fun `a lost admission acknowledgement cannot recreate money and an uncertain execution waits for evidence`() {
        PostgresFixture.dml().use { pg ->
            val f = Fixture(pg)
            val a = f.account
            f.enable()
            val finished = f.input()
            a.events.accept(a.outcome(finished.requestId(), "attempt", "undelivered").put("dispatched", false))
            assertThrows(ResponseStatusException::class.java) { f.wallets.admission.reserve(finished) }
            val canceled = f.input()
            f.wallets.admission.releaseUndispatched(f.team, canceled.requestId())
            assertThrows(ResponseStatusException::class.java) { f.wallets.admission.reserve(canceled) }
            val r = f.input()
            f.wallets.admission.reserve(r)
            a.events.accept(a.outcome(r.requestId(), "attempt", "undelivered").put("dispatched", true).put("httpStatus", 504))
            f.balance(f.hold, f.hold)
            a.ledger.recheck(r.requestId())
            f.balance(f.hold, f.hold)
            a.events.accept(a.finish(r.requestId(), "attempt", "A", 0, 0, 0).put("reason", "http_error"))
            f.balance(f.hold, BigDecimal.ZERO)
        }
    }

    @Test fun tokenOverrunSettlesOnceWithinReservation() {
        PostgresFixture.dml().use { pg ->
            val f = Fixture(pg)
            val a = f.account
            f.enable(BigDecimal.TEN)
            var balance = BigDecimal.TEN
            // Input costs 0.96 per million, output 1.92. The last case consumes the exact reservation.
            for ((input, output, price) in listOf(
                Triple(0L, 100_001L, BigDecimal("0.19200192")),
                Triple(1_000_001L, 0L, BigDecimal("0.96000096")),
                Triple(0L, 600_000L, f.hold)
            )) {
                val r = f.input()
                val id = r.requestId()
                f.wallets.admission.reserve(r)
                a.events.accept(a.finish(id, "x", "A", 0, input, output))
                a.events.accept(a.outcome(id, "x").put("dispatched", true))
                balance -= price
                f.balance(balance, BigDecimal.ZERO)
                repeat(2) { a.ledger.recheck(id) }
                val bill = pg.db.queryForMap("SELECT hold_state,sale_status,sale_amount FROM billing_request WHERE request_id=?", id)
                assertEquals("settled", bill["hold_state"])
                assertEquals("priced", bill["sale_status"])
                assertEquals(0, price.compareTo(bill["sale_amount"] as BigDecimal))
                val debit = pg.db.queryForList("SELECT amount FROM billing_wallet_entry WHERE request_id=? AND kind='sale'", BigDecimal::class.java, id)
                assertEquals(0, price.negate().compareTo(debit.single()))
                f.balance(balance, BigDecimal.ZERO)
            }
        }
    }

    @Test fun chargeAboveReservationStaysInReview() {
        PostgresFixture.dml().use { pg ->
            val f = Fixture(pg)
            val a = f.account
            f.enable(BigDecimal.TEN)
            val r = f.input()
            f.wallets.admission.reserve(r)
            val event = a.finish(r.requestId(), "x", "A", 0, 0, 600_001)
            a.events.accept(event)
            a.events.accept(a.outcome(r.requestId(), "x").put("dispatched", true))
            val review = f.wallets.history.reservations(f.team, "review", 50, 0,history).single()
            assertEquals("wallet_above_reservation", review["reason"])
            assertEquals("wallet_above_reservation", a.reports.request(r.requestId())["sale_status"])
            assertEquals(BigDecimal("-1"), a.reports.request(r.requestId())["sale_amount"])
            f.balance(BigDecimal.TEN, f.hold)
            repeat(2) { f.wallets.admission.operatorRelease(f.team, r.requestId(), "supplier confirmed erroneous receipt") }
            a.ledger.recheck(r.requestId())
            f.balance(BigDecimal.TEN, BigDecimal.ZERO)
            assertTrue(f.wallets.history.entries(f.team, 50, 0,history).none { it["kind"] == "sale" })
        }
    }
}
