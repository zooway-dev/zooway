package org.zooway.control.billing

import org.zooway.common.billing.WalletReservation
import org.zooway.common.observability.GatewayRequestId
import org.zooway.control.PostgresFixture
import org.zooway.control.billing.wallet.WalletFunding
import org.zooway.control.config.InferenceRetention
import org.zooway.control.observability.fixture.billingEvents
import org.zooway.control.observability.fixture.inferenceRecords
import org.zooway.control.observability.fixture.reportIngestion
import org.zooway.control.observability.fixture.requestArchives
import org.zooway.control.observability.fixture.traceService
import org.zooway.control.pricing.PricingQuery
import java.math.BigDecimal
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.Statement
import java.time.Duration
import javax.sql.DataSource
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DelegatingDataSource
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.transaction.support.TransactionTemplate

internal class BillingBatchQueriesTest {
    // Counts client statements on the production HTTP path, including the source receipt, wallet and dirty-bucket flush.
    // This fixture uses the same single-argument JDBC prepareStatement/createStatement overloads as JdbcTemplate.
    private class Counted(source: DataSource) : DelegatingDataSource(source) {
        var statements = 0
        override fun getConnection(): Connection {
            val conn = super.getConnection()
            return object : Connection by conn {
                override fun prepareStatement(sql: String): PreparedStatement { statements++; return conn.prepareStatement(sql) }
                override fun createStatement(): Statement { statements++; return conn.createStatement() }
            }
        }
    }

    @Test fun `32 charged requests use one set of queries per report not per event`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val owner = BillingLedgerTest.Accounts(pg)
            val wallets = WalletFixture(pg.db,pg.tx,PricingQuery(pg.db))
            pg.db.update("UPDATE catalog_model SET context_window=1000,max_output_tokens=100 WHERE id='type'")
            wallets.funding.configure(owner.team,"PREPAID","CNY")
            wallets.funding.fund(owner.team,java.util.UUID.randomUUID(),WalletFunding("CNY",BigDecimal.TEN,"test"),pg.financeActor)
            val counted = Counted(requireNotNull(pg.db.dataSource))
            val db = JdbcTemplate(counted)
            val tx = TransactionTemplate(JdbcTransactionManager(counted))
            val history = InferenceRetention(Duration.ofDays(30))
            val receiver = billingEvents(db,tx,pg.mapper,billingLedger(db,tx,pg.mapper,PricingQuery(db)))
            val reports = reportIngestion(db,tx,pg.mapper,traceService(db,pg.mapper),receiver::acceptBatch,
                inferenceRecords(db,pg.mapper,history,tx),pg.requestHistory(),requestArchives(db,history,tx))
            fun post(service: String, origin: String, rows: List<tools.jackson.databind.JsonNode>): Int {
                counted.statements=0
                val body = rows.joinToString("\n",postfix="\n").toByteArray()
                assertEquals(204,reports.receive(service,origin,"billing","a".repeat(64),0,body).status)
                return counted.statements
            }
            fun run(n: Int): Pair<Int,Int> {
                val ids = List(n) { GatewayRequestId.create(owner.accepted) }
                for (id in ids) wallets.admission.reserve(org.zooway.common.billing.WalletReservation.Request(
                    owner.team,id,owner.customer,"openai-chat",listOf("A"),owner.accepted,"gw",null))
                val finishes = ids.map { owner.finish(it,"one","A",0,4,1) }
                val outcomes = ids.map { owner.outcome(it,"one").put("dispatched",true).put("attemptCount",1) }
                return post("protocol","ok-$n",finishes) to post("gateway","ok-$n",outcomes)
            }
            val single = run(1)
            val full = run(32)
            assertTrue(single.first>0 && single.second>0)
            assertTrue(full.first<=single.first+2 && full.second<=single.second+2, "single=$single, 32 requests=$full")
            assertEquals(33,pg.db.queryForObject("SELECT count(*) FROM billing_wallet_entry WHERE kind='sale'",Int::class.java))
            println("Billing HTTP JDBC statements (protocol, gateway): 1 request $single, 32 requests $full")
            val key = pg.apiKey(owner.team)
            fun errors(n: Int): Pair<Int,Int> {
                val ids = List(n) { GatewayRequestId.create(owner.accepted) }
                for (id in ids) wallets.admission.reserve(WalletReservation.Request(owner.team,id,owner.customer,"openai-chat",
                    listOf("A"),owner.accepted,"gw",key).withRateEstimate(1100))
                val finishes = ids.mapIndexedNotNull { i,id ->
                    when (i%4) {
                        0 -> null // Unsent, with no competing evidence.
                        2 -> owner.finish(id,"one","A",0,4,10001)
                        3 -> owner.finish(id,"one","A",0,0,0).put("reason","http_error")
                        else -> owner.finish(id,"one","A",0,4,1) // Contradicts the Gateway's non-dispatch claim.
                    }
                }
                val outcomes = ids.mapIndexed { i,id ->
                    owner.outcome(id,"one",if (i%4==2) "delivered" else "undelivered")
                        .put("dispatched",i%4>=2).put("attemptCount",if (i%4==0) 0 else 1).put("keyId",key.toString())
                }
                val cost = post("protocol","error-$n",finishes) to post("gateway","error-$n",outcomes)
                post("gateway","error-replay-$n",outcomes)
                val actual = pg.db.queryForList("""SELECT r.request_id,r.hold_state,r.hold_reason,w.actual
                    FROM billing_request r JOIN customer_rate_token_window w USING(request_id)
                    WHERE r.request_id=ANY(?::text[])""",ids.toTypedArray()).associateBy { it["request_id"] }
                val states = listOf("released" to "not_dispatched","review" to "wallet_dispatch_conflict",
                    "review" to "wallet_above_reservation","released" to "not_billable")
                for ((i,id) in ids.withIndex()) {
                    val row = actual.getValue(id)
                    assertEquals(states[i%4],row["hold_state"] to row["hold_reason"])
                    if (i%4==0) assertEquals(0L,row["actual"])
                }
                return cost
            }
            val smallErrors=errors(4)
            val largeErrors=errors(32)
            assertTrue(largeErrors.first<=smallErrors.first+2 && largeErrors.second<=smallErrors.second+2,
                "4 errors=$smallErrors, 32 errors=$largeErrors")
            // Both receipts already contain the same two facts. Only the order determines whether a hold was released
            // before the supplier's evidence arrived; a later contradiction must never withdraw from a different hold.
            val pair = List(2) { GatewayRequestId.create(owner.accepted) }
            for (id in pair) wallets.admission.reserve(WalletReservation.Request(owner.team,id,owner.customer,"openai-chat",
                listOf("A"),owner.accepted,"gw",key))
            fun unsent(id: String) = owner.outcome(id,"one","undelivered").put("dispatched",false)
            val later = listOf(unsent(pair[0]),owner.finish(pair[0],"one","A",0,1,1),
                owner.finish(pair[1],"one","A",0,1,1),unsent(pair[1]))
            repeat(2) { assertTrue(receiver.acceptBatch(later)) }
            val order = db.queryForList("""SELECT request_id,hold_state,hold_reason,sale_status FROM billing_request
                WHERE request_id=ANY(?::text[])""",pair.toTypedArray()).associateBy { it["request_id"] }
            assertEquals("released",order.getValue(pair[0])["hold_state"])
            assertEquals("not_dispatched",order.getValue(pair[0])["hold_reason"])
            assertEquals("review",order.getValue(pair[1])["hold_state"])
            assertTrue(order.values.all { it["sale_status"]=="wallet_dispatch_conflict" })
            val retained = pg.db.queryForObject("SELECT sum(hold_amount) FROM billing_request WHERE hold_state='review'",BigDecimal::class.java)!!
            assertEquals(0,retained.compareTo(wallets.query.view(owner.team).reserved))
            assertEquals(33,pg.db.queryForObject("SELECT count(*) FROM billing_wallet_entry WHERE kind='sale'",Int::class.java))
            println("Mixed errors HTTP JDBC statements (protocol, gateway): 4 requests $smallErrors, 32 requests $largeErrors")
        }
    }
}
