package org.zooway.control.billing

import org.zooway.common.billing.WalletReservation
import org.zooway.common.observability.GatewayRequestId
import org.zooway.control.PostgresFixture
import org.zooway.control.api.admin.billing.BillingListsController
import org.zooway.control.api.admin.billing.WalletController
import org.zooway.control.api.admin.observability.TaskQueryController
import org.zooway.control.asTestOperator
import org.zooway.control.billing.ledger.billingWeek
import org.zooway.control.billing.ledger.openBillingRequest
import org.zooway.control.billing.reports.PostpaidQuery
import org.zooway.control.billing.reports.historyWeeks
import org.zooway.control.billing.reports.reservationWindow
import org.zooway.control.billing.wallet.BillingAlertQuery
import org.zooway.control.billing.wallet.WalletFunding
import org.zooway.control.config.BillingAlertSettings
import org.zooway.control.http.ControlProblem
import org.zooway.control.http.HistoryWindow
import org.zooway.control.maintenance.prepareLedgerWeek
import org.zooway.control.pageApi
import org.zooway.control.pageResult
import org.zooway.control.pricing.PricingQuery
import org.zooway.control.reporting.BillDirectoryQuery
import org.zooway.control.tasks.TaskQuery
import java.sql.Timestamp
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset.UTC
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.setup.MockMvcBuilders

internal class LedgerHistoryWindowTest {
    @Test fun `a late debit still belongs to its posting day and uses only the needed original ledger weeks`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val a = BillingLedgerTest.Accounts(pg)
            pg.db.update("UPDATE catalog_model SET context_window=1000000,max_output_tokens=100000 WHERE id='type'")
            val wallets = WalletFixture(pg.db,pg.tx,PricingQuery(pg.db))
            wallets.funding.configure(a.team,"PREPAID","CNY")
            val today = LocalDate.now(UTC)
            val current = today.with(DayOfWeek.MONDAY)
            val old = current.minusWeeks(2)
            prepareLedgerWeek(pg.db,pg.tx,old)
            val then = old.plusDays(2).atStartOfDay(UTC).toInstant()
            val day = today.atStartOfDay(UTC).toInstant()
            val window = HistoryWindow.require(day,day.plus(Duration.ofDays(1)))
            val funding = UUID.randomUUID()
            val opaque = "batch-or-realtime-" + UUID.randomUUID()
            val ids = setOf(GatewayRequestId.create(then),opaque)
            pg.tx.executeWithoutResult {
                pg.db.billingWeek("funding",funding.toString(),then)
                pg.db.openBillingRequest(opaque,then)
            }
            wallets.funding.fund(a.team,funding,WalletFunding("CNY","100".toBigDecimal(),"bank transfer"),pg.financeActor)
            for (id in ids) {
                val request = WalletReservation.Request(a.team,id,a.customer,"openai-chat",listOf("A","B"),a.accepted,"pod")
                wallets.admission.reserve(request)
                repeat(2) {
                    assertTrue(a.events.accept(a.outcome(id,"one").put("dispatched",true)))
                    assertTrue(a.events.accept(a.finish(id,"one","B",0,100,50)))
                }
            }
            val entries = wallets.history.entries(a.team,20,0,window)
            assertEquals(3,entries.size)
            assertEquals(ids,entries.filter { it["kind"] == "sale" }.map { it["request_id"] }.toSet())
            assertEquals(ids,wallets.history.reservations(a.team,"settled",20,0,window).map { it["request_id"] }.toSet())
            verifyWalletPages(a,wallets,window,funding,ids,entries.last()["reference"])
            assertEquals(2L,BillDirectoryQuery(pg.reporting,pg.mapper).bills(a.team,window,null,1,10)["total"])
            assertEquals(2,a.reports.teamRequests(a.team,window.from,window.to,10,0).size)
            assertEquals(1,pg.db.queryForObject("SELECT cardinality(history_extra_days) FROM billing_ledger_week WHERE ledger_week=?",
                Int::class.java,old))
            val last = (entries.first()["create_time"] as Timestamp).toInstant()
            assertTrue(wallets.history.entries(a.team,20,0,HistoryWindow.require(day,last)).all { (it["create_time"] as Timestamp).toInstant() < last })

            val weeks = pg.db.historyWeeks(window)
            val leaves = pg.db.queryForList("""EXPLAIN (ANALYZE, BUFFERS) SELECT reference FROM billing_wallet_entry e
                WHERE e.ledger_week IN $weeks AND e.team_id=? AND e.create_time>=? AND e.create_time<? AND NOT e.deleted""",
                String::class.java,a.team,Timestamp.from(window.from),Timestamp.from(window.to)).joinToString("\n")
            assertTrue(leaves.contains("billing_wallet_entry_w_" + old.toString().replace("-","")), leaves)
            assertTrue(leaves.contains("billing_wallet_entry_w_" + current.toString().replace("-","")), leaves)
            assertFalse(leaves.contains("billing_wallet_entry_w_" + current.minusWeeks(1).toString().replace("-","")), leaves)
            println("Ledger history EXPLAIN\n$leaves")
        }
    }

    @Test fun `closed holds keep their own owner and exact creation time when sale attributes differ`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val team = BillingLedgerTest.Accounts(pg).team
            val wallets = WalletFixture(pg.db,pg.tx,PricingQuery(pg.db))
            wallets.funding.configure(team,"PREPAID","CNY")
            val at = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
            val window = HistoryWindow.require(at,at.plusSeconds(10))
            val ids = (0..3).map { GatewayRequestId.create(at.plusMillis(it.toLong())) }
            pg.tx.executeWithoutResult {
                for ((i,id) in ids.withIndex()) {
                    val week = pg.db.openBillingRequest(id,at)
                    val saleOwner = if (i==0) UUID(0,0) else team
                    val accepted = if (i==1) at.minus(Duration.ofDays(1)) else at
                    pg.db.update("""UPDATE billing_request SET hold_state='released',hold_team_id=?,hold_wallet_backed=true,
                        team_id=?,accepted_at=?,hold_created_at=? WHERE request_id=? AND ledger_week=?""",
                        team,saleOwner,Timestamp.from(accepted),Timestamp.from(if(i==3) window.to else at),id,week)
                }
            }
            for (state in listOf(null,"released")) {
                assertEquals(ids.take(3).toSet(),wallets.history.reservations(team,state,20,0,window).map { it["request_id"] }.toSet())
                assertTrue(wallets.history.reservations(UUID(0,0),state,20,0,window).isEmpty())
            }
        }
    }

    @Test fun `the open holds queue has one precise exception`() {
        assertNull(reservationWindow("held",null,null))
        assertNull(reservationWindow("review",null,null))
        val at = Instant.parse("2026-03-01T00:00:00Z")
        for (state in listOf(null,"settled","released","")) {
            assertEquals("HISTORY_RANGE_REQUIRED", assertThrows(ControlProblem::class.java) {
                reservationWindow(state,null,null)
            }.body.properties?.get("code"))
        }
        assertThrows(ControlProblem::class.java) { reservationWindow("review",at,null) }
        assertThrows(ControlProblem::class.java) { reservationWindow("held",at,at) }
        assertThrows(ControlProblem::class.java) { reservationWindow("held",at,at.plus(Duration.ofDays(94))) }
    }

    @Test fun `two Control transactions can post into old weeks in the opposite order`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val today = LocalDate.now(UTC)
            val weeks = listOf(today.with(DayOfWeek.MONDAY).minusWeeks(3),today.with(DayOfWeek.MONDAY).minusWeeks(2))
            weeks.forEach { prepareLedgerWeek(pg.db,pg.tx,it) }
            val gate = CyclicBarrier(2)
            fun postBoth(order: List<LocalDate>) = pg.tx.executeWithoutResult {
                for ((index,week) in order.withIndex()) {
                    val id = GatewayRequestId.create(week.atStartOfDay(UTC).toInstant())
                    pg.db.openBillingRequest(id,Instant.now())
                    if (index==0) gate.await(5,TimeUnit.SECONDS)
                }
            }
            Executors.newFixedThreadPool(2).use { workers ->
                val jobs = listOf(weeks,weeks.reversed()).map { order -> workers.submit { postBoth(order) } }
                jobs.forEach { it.get(10,TimeUnit.SECONDS) }
            }
            assertEquals(2,pg.db.queryForObject("SELECT count(*) FROM billing_ledger_week WHERE history_extra_days=ARRAY[?::date]",
                Int::class.java,today))
        }
    }

    @Test fun `a fallback bill rounded to midnight by PostgreSQL is found by its stored instant`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val midnight = LocalDate.now(UTC).with(DayOfWeek.MONDAY).atStartOfDay(UTC).toInstant()
            val before = midnight.minusNanos(1)
            val id = GatewayRequestId.create(before)
            pg.tx.executeWithoutResult { pg.db.openBillingRequest(id,before) }
            assertEquals(midnight, pg.db.queryForObject("SELECT first_seen_at FROM billing_request WHERE request_id=?",
                Timestamp::class.java,id)!!.toInstant())
            val bills = BillDirectoryQuery(pg.reporting,pg.mapper)
            fun count(from: Instant,to: Instant) = bills.bills(null,HistoryWindow.require(from,to),null,1,10)["total"]
            assertEquals(1L,count(midnight,midnight.plusNanos(1)))
            assertEquals(0L,count(midnight.plusNanos(1),midnight.plusNanos(2)))
        }
    }

    private fun verifyWalletPages(a: BillingLedgerTest.Accounts, wallets: WalletFixture, window: HistoryWindow,
                                  funding: UUID, ids: Set<String>, lastReference: Any?) {
        val pg = a.pg
        val alerts = BillingAlertQuery(pg.db,BillingAlertSettings(Duration.ofHours(1),Duration.ofMinutes(1)))
        val http = MockMvcBuilders.standaloneSetup(
            WalletController(a.credentials,wallets.funding,wallets.admission,wallets.history,alerts,PostpaidQuery(pg.db))
        ).pageApi(pg.mapper).build()
        fun read(path: String, code: Int = 200, team: UUID = a.team) = http.perform(
            get("/admin/billing/wallets/$team/$path").with { it.asTestOperator() }
        ).andReturn().response.pageResult(pg.mapper,code)["data"]
        val dates = "from=${window.from}&to=${window.to}"
        assertTrue(read("entries?$dates&limit=1&offset=1").isArray)
        val page = read("entries?$dates&page=2&size=2")
        assertEquals(2,page["page"].asInt())
        assertEquals(2,page["size"].asInt())
        assertEquals(3,page["total"].asInt())
        assertEquals(1,page["items"].size())
        assertEquals(lastReference,page["items"][0]["reference"].asString())
        assertTrue(page["items"][0].has("createTime"))
        assertTrue(page["items"][0]["amount"].isString)
        assertEquals(0,read("entries?$dates&page=3&size=2")["items"].size())
        val exact = read("entries?reference=$funding")
        assertEquals(1,exact["total"].asInt())
        assertEquals(funding.toString(),exact["items"][0]["reference"].asString())
        assertEquals(0,read("entries?reference=$funding",team=UUID(0,0))["total"].asInt())
        for (id in ids) {
            val result = read("reservations?requestId=$id&state=settled")
            assertEquals(1,result["total"].asInt())
            assertEquals(id,result["items"][0]["requestId"].asString())
            assertEquals(0,read("reservations?requestId=$id&state=held")["total"].asInt())
            assertEquals(0,read("reservations?requestId=$id",team=UUID(0,0))["total"].asInt())
        }
        assertEquals(2,read("reservations?$dates&page=2&size=1&state=settled")["total"].asInt())
        assertEquals(0,read("reservations?state=review&page=1")["total"].asInt())
        for (kind in listOf("entries","reservations")) {
            read("$kind?$dates&page=1&limit=1",400)
            read("$kind?$dates&size=1&offset=1",400)
            read("$kind?$dates&page=0",400)
            read("$kind?$dates&size=201",400)
        }
    }

    @Test fun `HTTP financial and task history rejects missing reversed and overlong dates before querying`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val a = BillingLedgerTest.Accounts(pg)
            val wallets = WalletFixture(pg.db,pg.tx,PricingQuery(pg.db))
            val alerts = BillingAlertQuery(pg.db,BillingAlertSettings(Duration.ofHours(1),Duration.ofMinutes(1)))
            val http = MockMvcBuilders.standaloneSetup(
                BillingListsController(a.credentials,BillDirectoryQuery(pg.reporting,pg.mapper)),
                TaskQueryController(a.credentials,TaskQuery(pg.db)),WalletController(a.credentials, wallets.funding, wallets.admission, wallets.history, alerts, PostpaidQuery(pg.db))
            ).pageApi(pg.mapper).build()
            val wallet = "/admin/billing/wallets/${a.team}"
            val from = "2026-01-01T00:00:00Z"
            val over = "2026-07-01T00:00:00Z"
            for (path in listOf("/admin/billing/requests","/admin/billing/tasks","$wallet/entries","$wallet/reservations")) {
                for ((params,expected) in listOf(emptyMap<String,String>() to "from 和 to",
                    mapOf("from" to from) to "from 和 to",mapOf("from" to from,"to" to from) to "早于",
                    mapOf("from" to from,"to" to over) to "最多")) {
                    val query = get(path).with { it.asTestOperator() }
                    params.forEach { (k,v) -> query.param(k,v) }
                    val result = http.perform(query).andReturn().response
                    assertTrue(result.pageResult(pg.mapper,400)["message"].asString().contains(expected),path)
                }
            }
            for (state in listOf("held","review")) http.perform(
                get("$wallet/reservations").param("state",state).with { it.asTestOperator() }).andReturn().response.pageResult(pg.mapper)
        }
    }
}
