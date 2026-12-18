package org.zooway.control.commerce

import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.store.TeamRepo
import org.zooway.control.audit.OperatorAuditRepo
import org.zooway.control.billing.wallet.WalletRepo
import org.zooway.control.config.PaymentCheckoutSettings
import org.zooway.control.config.SystemConfigRepo
import org.zooway.control.payments.channel.PaymentReceipt
import org.zooway.control.referral.PersonalSignupManager
import org.zooway.control.referral.ReferralManager
import org.zooway.control.referral.ReferralRepo
import org.zooway.control.referral.ReferralUpdate
import java.math.BigDecimal
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.env.MockEnvironment
import org.springframework.web.server.ResponseStatusException

internal class RechargeSettlementTest {
    private class Accounts(val pg:PostgresFixture, val currency: String = "CNY") {
        val db=pg.db
        val refs=ReferralRepo(db)
        val teams=TeamRepo(db)
        val wallets=WalletRepo(db)
        val personal=PersonalSignupManager(teams,wallets,refs,currency)
        val orders=RechargeRepo(db)
        val config=SystemConfigRepo(db)
        val policies=ReferralManager(config, OperatorAuditRepo(db))
        val funds=RechargeManager(orders,teams,wallets,refs,PaymentCheckoutSettings(MockEnvironment()),config)
        val offer=UUID.randomUUID()
        fun user():UUID = UUID.randomUUID().also {
            db.update("INSERT INTO account_user(id,login,password_hash) VALUES (?,?,'fixture')",it,it.toString())
        }
        fun team(user:UUID,code:String?=null):UUID=pg.tx.execute { personal.create(user,user.toString(),code) }
        fun code(user:UUID):String=db.queryForObject("SELECT code FROM referral_profile WHERE user_id=?",String::class.java,user)!!
        fun offer() { pg.tx.executeWithoutResult { funds.saveOffer(offer,OfferUpdate("fixture",currency,amount=BigDecimal.TEN,
            bonusAmount=BigDecimal("2.50"),enabled=true),true) } }
        fun policy(mode:String,cap:String="-1") { pg.tx.executeWithoutResult {
            policies.save(ReferralUpdate(true,mode,BigDecimal("0.05"),BigDecimal("-1"),BigDecimal(cap)))
        } }
        fun order(user:UUID,team:UUID):UUID = UUID.randomUUID().also { id ->
            val input=OrderInput(team,offer,"stripe")
            pg.tx.executeWithoutResult { funds.reserve(id,user,input,funds.quote(user,input),1) }
        }
        fun notify(id:UUID, outcome:String="paid", trade:String="cs_$id", amount:BigDecimal=BigDecimal.TEN) {
            pg.tx.executeWithoutResult { funds.apply("stripe",PaymentReceipt(id,1,"CNY",amount,trade,outcome)) }
        }
        fun amount(team:UUID)=db.queryForObject("SELECT balance FROM billing_wallet WHERE team_id=?",BigDecimal::class.java,team)!!
        fun expectMoney(expected:String,value:BigDecimal) = assertEquals(0,BigDecimal(expected).compareTo(value))
        fun count(query:String,vararg args:Any)=db.queryForObject(query,Int::class.java,*args)!!
    }

    private fun together(vararg actions:()->Unit) {
        val gate=CountDownLatch(1)
        Executors.newFixedThreadPool(actions.size).use { pool ->
            val tasks=actions.map { action -> pool.submit { gate.await(); action() } }
            gate.countDown()
            tasks.forEach { it.get(15,TimeUnit.SECONDS) }
        }
    }

    @Test fun `Creem test orders need an isolated deployment even after switching credentials or completing manually`() {
        PostgresFixture.dml().use { pg ->
            val a = Accounts(pg,"USD")
            val buyer = a.user()
            val team = a.team(buyer)
            a.offer()
            pg.db.update("UPDATE account_user SET email=? WHERE id=?", "buyer@example.org", buyer)
            val sandbox = RechargeManager(a.orders,a.teams,a.wallets,a.refs,PaymentCheckoutSettings(
                MockEnvironment().withProperty("control.payments.creem-allow-test-settlement","true")),a.config)
            val input = OrderInput(team,a.offer,"creem")
            val id = UUID.randomUUID()
            assertThrows(ResponseStatusException::class.java) { pg.tx.execute { a.funds.quote(buyer,input) } }
            pg.tx.executeWithoutResult { a.funds.saveOffer(a.offer,OfferUpdate(creemProductId="prod_original"),false) }
            val quote = pg.tx.execute { a.funds.quote(buyer,input) }
            assertThrows(ResponseStatusException::class.java) { pg.tx.executeWithoutResult { a.funds.reserve(id,buyer,input,quote,1,true) } }
            pg.tx.executeWithoutResult { sandbox.reserve(id,buyer,input,quote,1,true) }
            pg.tx.executeWithoutResult { a.funds.saveOffer(a.offer,OfferUpdate(creemProductId="prod_replacement"),false) }
            val receipt = PaymentReceipt(id,1,"USD",BigDecimal.TEN,"ord_fixture","paid",
                productId="prod_original",sessionId="ch_fixture",grossMinor=1210,taxMinor=210)
            val manual = ManualCredit("ord_fixture","已核对测试商户流水")
            assertThrows(ResponseStatusException::class.java) { pg.tx.executeWithoutResult { a.funds.apply("creem",receipt) } }
            assertThrows(ResponseStatusException::class.java) { pg.tx.executeWithoutResult { a.funds.complete(id,manual) } }
            a.expectMoney("0",a.amount(team))
            pg.tx.executeWithoutResult { sandbox.complete(id,manual) }
            val history = RechargeQuery(a.db)
            assertNull(history.one(null,id)["providerPaidMinor"])
            repeat(2) { pg.tx.executeWithoutResult { sandbox.apply("creem",receipt) } }
            a.orders.bindSession(id,"ch_fixture")
            val result = history.one(null,id)
            assertEquals(listOf("prod_original",true,"1210","210"),listOf(
                result["creemProductId"],result["creemTestMode"],result["providerPaidMinor"],result["providerTaxMinor"]))
            a.expectMoney("12.50",a.amount(team))
        }
    }

    @Test fun `two different paid orders racing manual completion and replay reward only the first once`() {
        PostgresFixture.dml().use { pg ->
            val a=Accounts(pg)
            val inviter=a.user()
            val personal=a.team(inviter)
            val buyer=a.user()
            val team=a.team(buyer,a.code(inviter))
            a.offer()
            a.policy("first_recharge")
            val first=a.order(buyer,team)
            val second=a.order(buyer,team)
            a.orders.bindSession(first,"cs_$first")
            assertTrue(a.orders.matchesSession(first,"cs_$first"))
            assertFalse(a.orders.matchesSession(first,"cs_other"))
            assertThrows(ResponseStatusException::class.java) { a.notify(first,trade="cs_other") }
            a.notify(first,"expired")
            together({ a.notify(first) }, { pg.tx.executeWithoutResult { a.funds.complete(first,ManualCredit("cs_$first","凭渠道流水复核")) } },
                { a.notify(second) })
            a.notify(first,"failed")
            a.expectMoney("25",a.amount(team))
            a.expectMoney("0.5",a.amount(personal))
            assertEquals(5,a.count("SELECT count(*) FROM billing_wallet_entry WHERE operator_id='SYSTEM' AND kind IN ('recharge','bonus','referral_bonus')"))
            assertEquals(1,a.count("SELECT count(*) FROM referral_reward WHERE status='credited'"))
            val third=a.order(buyer,team)
            assertThrows(ResponseStatusException::class.java) { a.notify(third,trade="cs_$first") }
            assertThrows(ResponseStatusException::class.java) { a.notify(third,amount=BigDecimal("0.1")) }
            assertEquals("pending",pg.db.queryForObject("SELECT status FROM recharge_order WHERE id=?",String::class.java,third))
            a.policy("every_recharge","0.75")
            a.notify(third)
            a.expectMoney("0.75",a.amount(personal))
            a.expectMoney("37.5",a.amount(team))
        }
    }

    @Test fun `concurrent referrals share a currency cap and custom bonus is frozen before offer edits`() {
        PostgresFixture.dml().use { pg ->
            val a=Accounts(pg)
            val owner=a.user()
            val wallet=a.team(owner)
            val buyers=listOf(a.user(),a.user())
            val teams=buyers.map { a.team(it,a.code(owner)) }
            a.policy("every_recharge","0.60")
            pg.tx.executeWithoutResult {
                a.funds.saveOffer(a.offer,OfferUpdate("range","CNY","custom",BigDecimal("5"),BigDecimal("40"),
                    BigDecimal("10"),BigDecimal("2.5"),enabled=true),true)
            }
            fun reserve(index:Int, money:String):UUID = UUID.randomUUID().also { id ->
                val input=OrderInput(teams[index],a.offer,"stripe",BigDecimal(money))
                pg.tx.executeWithoutResult { a.funds.reserve(id,buyers[index],input,a.funds.quote(buyers[index],input),1) }
            }
            assertThrows(ResponseStatusException::class.java) { reserve(0,"4.99") }
            val low=reserve(0,"9.99")
            val high=reserve(1,"10")
            pg.tx.executeWithoutResult { a.funds.saveOffer(a.offer,OfferUpdate(bonusAmount=BigDecimal("5")),false) }
            pg.db.update("UPDATE recharge_order SET expires_at=now()-interval '1 minute' WHERE id=?",low)
            assertEquals(1,a.orders.expire())
            together({ a.notify(low,amount=BigDecimal("9.99")) },{ a.notify(high) })
            a.expectMoney("9.99",a.amount(teams[0]))
            a.expectMoney("12.50",a.amount(teams[1]))
            a.expectMoney("0.60",a.amount(wallet))
            assertEquals(2,a.count("SELECT count(*) FROM referral_reward WHERE status='credited'"))
        }
    }

    @Test fun `organization administrators without an owned wallet never receive personal rewards`() {
        PostgresFixture.dml().use { pg ->
            val a=Accounts(pg)
            val inviter=a.user()
            a.refs.ensure(inviter)
            // The historical account is team admin, with a matching CNY wallet, but has no personal owner record.
            val business=pg.tx.execute { a.teams.createPersonal(inviter,"Enterprise").also { a.wallets.createPersonal(it,"CNY") } }
            val buyer=a.user()
            val team=a.team(buyer,a.code(inviter))
            a.offer()
            a.policy("every_recharge")
            a.notify(a.order(buyer,team))
            a.expectMoney("12.5",a.amount(team))
            a.expectMoney("0",a.amount(business))
            assertEquals(1,a.count("SELECT count(*) FROM referral_reward WHERE status='skipped' AND reason='no_matching_personal_wallet'"))
            assertThrows(ResponseStatusException::class.java) { a.refs.bindNew(inviter,a.code(buyer)) }
            assertThrows(ResponseStatusException::class.java) { a.refs.bindNew(buyer,a.code(buyer)) }
            assertThrows(ResponseStatusException::class.java) { a.team(a.user(),"invalid-code") }
            assertThrows(ResponseStatusException::class.java) { a.order(inviter,team) }

            val usdOwner = a.user()
            val usdWallet = pg.tx.execute {
                PersonalSignupManager(a.teams,a.wallets,a.refs,"USD").create(usdOwner,"USD owner",null)
            }
            val anotherBuyer = a.user()
            val cnyWallet = a.team(anotherBuyer,a.code(usdOwner))
            a.notify(a.order(anotherBuyer,cnyWallet))
            a.expectMoney("0",a.amount(usdWallet))
            a.expectMoney("12.5",a.amount(cnyWallet))
            assertEquals(2,a.count("SELECT count(*) FROM referral_reward WHERE status='skipped' AND reason='no_matching_personal_wallet'"))
        }
    }
}
