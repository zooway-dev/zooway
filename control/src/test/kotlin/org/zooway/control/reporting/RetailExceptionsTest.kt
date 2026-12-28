package org.zooway.control.reporting

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.zooway.common.access.operatorAllows
import org.zooway.control.PostgresFixture
import org.zooway.control.billing.BillingLedgerTest
import org.zooway.control.commerce.RechargeQuery
import org.zooway.control.commerce.RechargeOffer
import org.zooway.control.dashboard.storefront.StorefrontQuery
import org.zooway.control.dashboard.storefront.supports
import org.zooway.control.http.HistoryWindow
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

internal class RetailExceptionsTest {
    private class Shop(val pg: PostgresFixture) {
        val account = BillingLedgerTest.Accounts(pg)
        val key = pg.apiKey(account.team)
        val order = UUID.randomUUID()
        val offer = UUID.randomUUID()
        val payer = pg.db.queryForObject("SELECT user_id FROM account_api_key WHERE id=?", UUID::class.java, key)!!
        val window = HistoryWindow.require(Instant.now().minusSeconds(3600), Instant.now().plusSeconds(60))

        init {
            pg.db.update("INSERT INTO referral_profile(user_id,personal_team_id) VALUES (?,?)", payer,account.team)
            pg.db.update("INSERT INTO billing_wallet(team_id,currency) VALUES (?,'CNY')", account.team)
            pg.db.update("""INSERT INTO recharge_offer(id,name,currency,mode,amount,max_amount,bonus_threshold,enabled,creem_product_id)
                VALUES (?,'basic','CNY','fixed',19,19,19,true,'prod_basic')""", offer)
            pg.db.update("""INSERT INTO recharge_order(id,team_id,payer_id,offer_id,channel,channel_version,currency,amount,
                bonus_amount,status,provider_trade_no,paid_at,expires_at,creem_product_id,create_time)
                VALUES (?,?,?,?,'creem',2,'CNY',19,1,'paid','receipt',now()-interval '10 minutes',now(),'prod_basic',
                    now()-interval '11 minutes')""", order,account.team,payer,offer)
        }

        fun credit() {
            pg.db.update("""INSERT INTO billing_wallet_entry(team_id,kind,reference,amount,create_time)
                VALUES (?,'recharge',?,19,now()-interval '9 minutes')""",account.team,order.toString())
        }

        fun list(issue: String, page: Int = 1) = RetailExceptionsQuery(pg.reporting).page(issue,window,page,1)
        fun single(issue: String) = (list(issue)["items"] as List<*>).single() as Map<*,*>
    }

    @Test fun `only a posted live personal payment for this version currency and available offer proves checkout`() {
        val path = "/admin/billing/recharge/issues"
        assertTrue(operatorAllows(setOf("finance"),path,"GET"))
        assertFalse(operatorAllows(setOf("audit","accounts","operations"),path,"GET"))
        PostgresFixture.dml().retainingOnFailure { pg ->
            val shop = Shop(pg)
            fun evidence() = StorefrontQuery(pg.db).paymentEvidence("creem",2,"CNY")
            assertNull(evidence())
            assertEquals(shop.order, shop.single("uncredited")["orderId"])
            assertEquals(1L, shop.list("uncredited",2)["total"])
            assertEquals(emptyList<Any>(),shop.list("uncredited",2)["items"])
            val orders = RechargeQuery(pg.db)
            assertEquals(1L,orders.page(null,shop.account.team,"paid","creem",1,5,shop.window)["total"])
            assertEquals(0L,orders.page(null,null,null,null,1,5,shop.window.copy(from = Instant.now()))["total"])
            shop.credit()
            assertEquals(0L, shop.list("uncredited")["total"])
            assertEquals(shop.order,evidence()?.get("orderId"))
            assertNull(StorefrontQuery(pg.db).paymentEvidence("creem",3,"CNY"))
            assertNull(StorefrontQuery(pg.db).paymentEvidence("creem",2,"USD"))
            pg.db.update("UPDATE recharge_offer SET enabled=false WHERE id=?",shop.offer)
            assertNull(evidence())
            pg.db.update("UPDATE recharge_offer SET enabled=true WHERE id=?",shop.offer)
            pg.db.update("UPDATE recharge_order SET creem_test_mode=true WHERE id=?",shop.order)
            assertNull(evidence())
            pg.db.update("UPDATE recharge_order SET creem_test_mode=false WHERE id=?",shop.order)
            pg.db.update("""INSERT INTO operator_audit(actor_type,method,route,action,target_type,target_id,summary)
                VALUES ('operator','POST','/complete','recharge.manually_completed','recharge_order',?,'{"alreadyPaid":false}')""",
                shop.order.toString())
            assertNull(evidence())
        }
    }

    @Test fun `test and mismatched Stripe sessions never prove live settlement`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val shop = Shop(pg)
            fun proof() = StorefrontQuery(pg.db).paymentEvidence("stripe",2,"CNY")
            pg.db.update("""UPDATE recharge_order SET channel='stripe',creem_product_id='',
                provider_trade_no='cs_test_example',checkout_session_id='cs_test_example' WHERE id=?""",shop.order)
            assertEquals(0L,shop.list("uncredited")["total"])
            shop.credit()
            assertNull(proof())
            pg.db.update("""UPDATE recharge_order SET provider_trade_no='cs_live_example',
                checkout_session_id='cs_live_other' WHERE id=?""",shop.order)
            assertNull(proof())
            pg.db.update("UPDATE recharge_order SET checkout_session_id=provider_trade_no WHERE id=?",shop.order)
            assertEquals(shop.order,proof()?.get("orderId"))
        }
    }

    @Test fun `offer must contain at least one payable amount in the wallet currency`() {
        val half = BigDecimal("0.50")
        val fixed = RechargeOffer(UUID.randomUUID(),"shop","JPY","fixed",half,half,half,BigDecimal.ZERO,1,true,"")
        assertFalse(fixed.supports("stripe"))
        assertTrue(fixed.copy(currency="CNY").supports("stripe"))
        assertFalse(fixed.copy(mode="custom",maxAmount=BigDecimal("0.99")).supports("stripe"))
        assertTrue(fixed.copy(mode="custom",maxAmount=BigDecimal.ONE).supports("stripe"))
        assertFalse(fixed.copy(mode="custom",maxAmount=BigDecimal.ONE).supports("creem"))
    }

    @Test fun `latest explicit failure belongs to the credited customer and a subsequent delivery clears it`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val shop = Shop(pg)
            val a = shop.account
            shop.credit()
            assertEquals(0L, shop.list("failedCall")["total"])
            assertTrue(a.events.accept(a.outcome("failed","none","undelivered").put("keyId",shop.key.toString())))
            assertEquals(shop.order, shop.single("failedCall")["orderId"])
            pg.db.update("UPDATE account_api_key SET diagnostic=true WHERE id=?",shop.key)
            assertEquals(0L, shop.list("failedCall")["total"])
            pg.db.update("UPDATE account_api_key SET diagnostic=false WHERE id=?",shop.key)
            pg.db.update("UPDATE billing_request SET accepted_at=now()-interval '12 minutes' WHERE request_id='failed'")
            assertEquals(0L, shop.list("failedCall")["total"])
            pg.db.update("UPDATE billing_request SET accepted_at=now()-interval '2 minutes' WHERE request_id='failed'")
            assertEquals("failed", shop.single("failedCall")["requestId"])
            pg.db.update("UPDATE billing_request SET outcome_fact='{}',sale_status='not_billable' WHERE request_id='failed'")
            assertEquals(0L, shop.list("failedCall")["total"])
            pg.db.update("""INSERT INTO billing_native_usage(billing_id,endpoint_id,event_kind,item_id,request_id,
                attempt_id,observed_at,evidence_rank,payload) VALUES ('failed','A','image','','native','first',now(),1,
                '{"taskStatus":"FAILED"}')""")
            assertEquals("failed",shop.single("failedCall")["requestId"])
            pg.db.update("""UPDATE billing_native_usage SET conflict_payload='{"conflict":true}' WHERE billing_id='failed'""")
            assertEquals(0L, shop.list("failedCall")["total"])
            assertTrue(a.events.accept(a.finish("recovered","ok","B",0,10,2)))
            assertTrue(a.events.accept(a.outcome("recovered","ok").put("keyId",shop.key.toString())))
            assertEquals(0L, shop.list("failedCall")["total"])
        }
    }

    @Test fun `a retry leaves one sale on the delivered channel and a separately searchable purchase on the other`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val shop = Shop(pg)
            val a = shop.account
            assertTrue(a.events.accept(a.finish("retry","first","A",0,10,2)))
            assertTrue(a.events.accept(a.finish("retry","last","B",0,10,2)))
            assertTrue(a.events.accept(a.outcome("retry","last").put("keyId",shop.key.toString())))
            pg.db.update("UPDATE billing_request SET sale_amount=2 WHERE request_id='retry'")
            pg.db.update("UPDATE billing_attempt SET purchase_amount=1 WHERE request_id='retry'")
            pg.db.update("""INSERT INTO billing_adjustment(id,request_id,attempt_id,currency,amount,reason,operator_id)
                VALUES (?,'retry','first','CNY',0.000000000000000001,'test',?)""", UUID.randomUUID(),pg.financeActor)
            val loss = shop.single("loss")
            assertEquals("A",loss["endpointId"])
            assertEquals(BigDecimal("1.000000000000000001"),loss["loss"])
            val bills = BillDirectoryQuery(pg.reporting,pg.mapper)
            assertEquals(0L,bills.bills(null,shop.window,null,1,5,endpointId="A")["total"])
            assertEquals(1L,bills.bills(null,shop.window,null,1,5,publicModel=a.customer,lossEndpoint="A",lossCurrency="CNY")["total"])
            val version = UUID.randomUUID()
            pg.db.update("""INSERT INTO pricing_card_version(version_id,card_id,effective_at,currency,cache_miss,multiplier,deleted)
                VALUES (?,'retired',now(),'CNY',1,1,true)""",version)
            fun quote(body: String) = pg.db.update("""UPDATE billing_attempt SET purchase_quote=
                jsonb_build_object('cardVersion',?::text) || ?::jsonb WHERE attempt_id='first'""",version,body)
            quote("""{"tokenRow":true}""")
            assertEquals(0L,shop.list("loss")["total"])
            pg.db.update("UPDATE pricing_card_version SET output=0 WHERE version_id=?",version)
            assertEquals("A",shop.single("loss")["endpointId"])
            quote("""{"quantities":{"cacheMiss":10,"cacheWrite":1,"output":2}}""")
            assertEquals(0L,shop.list("loss")["total"])
            quote("""{"quantities":{"cacheMiss":10,"cacheWrite":0,"output":2}}""")
            assertEquals("A",shop.single("loss")["endpointId"])
            quote("""{"unit":"NATIVE","quantities":{"audio":3},"combinedRates":{"audio":["audioInput","audioOutput"]}}""")
            assertEquals(0L,shop.list("loss")["total"])
            pg.db.update("""UPDATE pricing_card_version SET native_rates='{"audioInput":1,"audioOutput":1}'
                WHERE version_id=?""",version)
            assertEquals("A",shop.single("loss")["endpointId"])
            pg.db.update("UPDATE billing_attempt SET purchase_currency='USD' WHERE attempt_id='first'")
            assertEquals(0L,shop.list("loss")["total"])
            pg.db.update("""UPDATE billing_attempt SET purchase_currency='CNY',purchase_quote='{"priceSource":"DEFAULT_ZERO"}'
                WHERE attempt_id='first'""")
            assertEquals(0L,shop.list("loss")["total"])
        }
    }
}
