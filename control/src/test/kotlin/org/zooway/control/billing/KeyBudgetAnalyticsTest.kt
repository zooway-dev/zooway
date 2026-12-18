package org.zooway.control.billing

import org.zooway.common.billing.WalletReservation
import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.AccountFixture
import org.zooway.control.api.admin.billing.BillingListsController
import org.zooway.control.asTestOperator
import org.zooway.control.billing.reports.CostAnalyticsQuery
import org.zooway.control.billing.wallet.WalletFunding
import org.zooway.control.billing.wallet.keyBudgetUsed
import org.zooway.control.pricing.PricingQuery
import org.zooway.control.reporting.BillDirectoryQuery
import java.math.BigDecimal
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.server.ResponseStatusException

internal class KeyBudgetAnalyticsTest {
    @Test fun `postpaid credit includes customer adjustments and deducts receipts in the billed currency`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val account = BillingLedgerTest.Accounts(pg)
            val wallets = WalletFixture(pg.db, pg.tx, PricingQuery(pg.db))
            wallets.funding.configure(account.team, "POSTPAID")
            val id = "postpaid-correction"
            account.events.accept(account.finish(id, "a", "A", 0, 1000000, 0))
            account.events.accept(account.outcome(id, "a"))
            val sale = pg.db.queryForObject("SELECT sale_amount FROM billing_request WHERE request_id=?", BigDecimal::class.java, id)!!
            assertTrue(sale.signum() > 0)
            val correction = BigDecimal("0.75")
            account.ledger.adjust(id, UUID.randomUUID(), Adjustment("CNY", correction, "updated contract"), pg.financeActor)
            assertEquals(409, assertThrows(ResponseStatusException::class.java) {
                wallets.funding.configure(account.team, "POSTPAID", "USD", BigDecimal.TEN)
            }.statusCode.value())
            wallets.funding.configure(account.team, "POSTPAID", "CNY", BigDecimal.TEN)
            val used = sale + correction
            assertEquals(0, used.compareTo(wallets.query.view(account.team).creditUsed))
            val receipt = UUID.randomUUID()
            repeat(2) { wallets.funding.creditReceipt(account.team, receipt, WalletFunding("CNY", BigDecimal.ONE, "received"), pg.financeActor) }
            assertEquals(0, (used - BigDecimal.ONE).compareTo(wallets.query.view(account.team).creditUsed))
        }
    }

    @Test fun `postpaid key shares a UTC budget across concurrent gateways holds and settled bills`() {
        PostgresFixture.dml().use { pg ->
            val a = BillingLedgerTest.Accounts(pg)
            val key = pg.apiKey(a.team)
            val wallets = WalletFixture(pg.db,pg.tx,PricingQuery(pg.db))
            wallets.funding.configure(a.team,"POSTPAID")
            pg.db.update("UPDATE catalog_model SET context_window=1000000,max_output_tokens=100000 WHERE id='type'")
            pg.db.update("UPDATE account_api_key SET budget_limit=1.152,budget_period='daily' WHERE id=?",key)
            fun request() = WalletReservation.Request(a.team,UUID.randomUUID().toString(),a.customer,"openai-chat",
                listOf("A","B"),a.accepted,"test-node",key)
            val latch = CountDownLatch(1)
            fun reserve(): WalletReservation.Request? {
                val r = request()
                latch.await()
                return try {
                    wallets.admission.reserve(r)
                    r
                } catch (failure: ResponseStatusException) {
                    assertEquals(402,failure.statusCode.value())
                    null
                }
            }
            val admitted = Executors.newFixedThreadPool(4).use { workers ->
                val futures = (1..8).map { workers.submit<WalletReservation.Request?> { reserve() } }
                latch.countDown()
                futures.mapNotNull { it.get(20,TimeUnit.SECONDS) }.single()
            }
            assertEquals(0,wallets.admission.reserve(admitted).amount().compareTo(BigDecimal("1.152")))
            wallets.admission.releaseUndispatched(a.team,admitted.requestId())
            val next = request()
            wallets.admission.reserve(next)
            val finish = a.finish(next.requestId(),"B","B",50,50,50)
            val outcome = a.outcome(next.requestId(),"B").put("keyId",key.toString())
            repeat(2) { a.events.accept(finish);a.events.accept(outcome) }
            fun used(at: Instant) = pg.db.keyBudgetUsed(key, "daily", "CNY", Timestamp.from(at))
            val settled = pg.db.queryForObject("SELECT sale_amount FROM billing_request WHERE request_id=?",BigDecimal::class.java,next.requestId())!!
            assertTrue(settled.signum()>0 && settled<BigDecimal("1.152"))
            assertEquals(0,used(a.accepted).compareTo(settled))
            assertEquals(0,used(a.accepted.plusSeconds(86400)).signum())
            assertNull(wallets.query.view(a.team).balance)
            assertEquals(402,assertThrows(ResponseStatusException::class.java) { wallets.admission.reserve(request()) }.statusCode.value())
        }
    }

    @Test fun `costs include both attempted suppliers and one corrected sale with signed team and user ownership`() {
        PostgresFixture.dml().use { pg ->
            val a=BillingLedgerTest.Accounts(pg)
            val key=pg.apiKey(a.team)
            val id="two-attempts"
            pg.db.update("UPDATE pricing_team_terms SET tags=ARRAY['KA'] WHERE team_id=?",a.team)
            a.events.accept(a.finish(id,"first","A",0,1000000,0))
            a.events.accept(a.finish(id,"last","B",1000000,0,0))
            a.events.accept(a.outcome(id,"last").put("keyId",key.toString()))
            a.ledger.adjust(id,UUID.randomUUID(),Adjustment("CNY",BigDecimal("0.10"),"Contract adjustment"), pg.financeActor)
            val query=CostAnalyticsQuery(NamedParameterJdbcTemplate(pg.db))
            val end=a.accepted.plusSeconds(10)
            val result=query.overview("24h","KA",null,"CNY",end)
            fun number(row: Map<*,*>,name: String) = (row[name] as Number).toString().toBigDecimal()
            val summary=result["summary"] as Map<*,*>
            assertEquals(0,BigDecimal("5").compareTo(number(summary,"purchaseCost")))
            assertEquals(0,BigDecimal("0.34").compareTo(number(summary,"revenue")))
            assertEquals(0,BigDecimal("-4.66").compareTo(number(summary,"grossProfit")))
            assertEquals(true,((result["byModelCost"] as List<*>).single() as Map<*,*>)["inverted"])
            val user=(result["byUser"] as List<*>).single() as Map<*,*>
            assertEquals(1L,user["requests"])
            assertEquals(a.customer,user["topModel"])
            assertEquals(1000000L,number(user,"tokens").toLong())
            assertEquals(0,(query.overview("24h",null,null,"USD",end)["summary"] as Map<*,*>)["revenue"].toString().toBigDecimal().signum())
            val statement=a.reports.statement(a.team,a.accepted.minusSeconds(5),end)
            val day=(statement["dailyTrend"] as List<*>).single() as Map<*,*>
            assertEquals(0,number(day,"cacheHitRate").compareTo(BigDecimal.ONE))
            assertEquals(0,number(day,"amount").compareTo(BigDecimal("0.34")))
            val env=MockEnvironment().withProperty("control.accounts.admin-token",a.key)
                .withProperty("control.accounts.service-token",UUID.randomUUID().toString())
            val ops=MockHttpServletRequest().asTestOperator().apply { addHeader("Authorization","Bearer "+a.key) }
            val controller=BillingListsController(AccountFixture(pg.db, pg.tx).credentials(env), BillDirectoryQuery(pg.reporting, pg.mapper))
            val list=controller.bills(ops,a.team,a.accepted.minusSeconds(5),end,"priced",1,1)
            assertEquals(1L,list["total"])
            val bill=pg.mapper.valueToTree<tools.jackson.databind.JsonNode>(list["items"]).get(0)
            assertEquals(5,bill.path("purchases").get(0).path("amount").asInt())
            assertEquals("priced",bill.path("purchases").get(0).path("statuses").get(0).asString())
            assertEquals(1L,controller.bills(ops,a.team,a.accepted.minusSeconds(5),end,"priced",2,1)["total"])
            pg.db.update("UPDATE billing_attempt SET purchase_currency='USD' WHERE request_id=? AND attempt_id='first'",id)
            val mixed = query.overview("24h","KA",null,"CNY",end)["summary"] as Map<*,*>
            assertNull(mixed["grossProfit"])
        }
    }
}
