package org.zooway.control.billing

import org.zooway.common.billing.WalletReservation
import org.zooway.control.PostgresFixture
import org.zooway.control.billing.wallet.WalletFunding
import org.zooway.control.config.InferenceRetention
import org.zooway.control.observability.fixture.inferenceRecords
import org.zooway.control.observability.fixture.reportIngestion
import org.zooway.control.observability.fixture.requestArchives
import org.zooway.control.observability.fixture.traceService
import org.zooway.control.observability.ingest.ReportIngestionFacade
import org.zooway.control.observability.ingest.ReportReceipt
import org.zooway.control.pricing.PricingQuery
import org.zooway.control.pricing.TeamVersion
import java.math.BigDecimal
import java.sql.Timestamp
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.web.server.ResponseStatusException

internal class WalletReceiptBatchTest {
    @Test fun `two receipt sources settle the same two wallets in opposite request order and replay their ACKs`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val account = BillingLedgerTest.Accounts(pg)
            val other = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'second')", other)
            account.prices.team(other, TeamVersion("S"))
            pg.db.update("UPDATE catalog_model SET context_window=10000,max_output_tokens=1000 WHERE id='type'")
            val wallets = WalletFixture(pg.db, pg.tx, PricingQuery(pg.db))
            for (team in listOf(account.team, other)) {
                wallets.funding.configure(team, "PREPAID", "CNY")
                wallets.funding.fund(team, UUID.randomUUID(), WalletFunding("CNY", BigDecimal.ONE, "setup"), pg.financeActor)
            }
            val at = pg.db.queryForObject("SELECT clock_timestamp()", Timestamp::class.java)!!.toInstant()
            val owners = listOf(account.team, other, other, account.team)
            val events = owners.mapIndexed { i, team ->
                val id = "customer-order-$i"
                wallets.admission.reserve(WalletReservation.Request(team,id,account.customer,"openai-chat",listOf("A"),at,"gateway",null))
                account.events.accept(account.finish(id,"one","A",0,100,50).put("startedAt",at.toString()))
                account.outcome(id,"one").put("teamId",team.toString()).put("startedAt",at.toString()).put("dispatched",true)
            }
            val history = InferenceRetention(Duration.ofDays(30))
            val pages = pg.requestHistory(history.retention)
            val barrier = CyclicBarrier(2)
            fun node(synchronize: Boolean): ReportIngestionFacade {
                var calls = 0
                return reportIngestion(pg.db,pg.tx,pg.mapper,traceService(pg.db,pg.mapper),{ event ->
                    account.events.acceptBatch(event).also { if (synchronize && ++calls == 1) barrier.await(10,TimeUnit.SECONDS) }
                },inferenceRecords(pg.db,pg.mapper,history,pg.tx),pages,requestArchives(pg.db,history,pg.tx))
            }
            val batches = events.chunked(2).map { it.joinToString("\n",postfix="\n").toByteArray() }
            val segment = "b".repeat(64)
            // The first event is valid. Rejection of the next one must roll back both its sale and the source cursor.
            val bad = events.first().deepCopy().put("requestId","z-invalid").put("event","unsupported")
            val refused = (events.first().toString()+"\n"+bad.toString()+"\n").toByteArray()
            assertThrows(ResponseStatusException::class.java) { node(false).receive("gateway","bad","billing",segment,0,refused) }
            assertEquals(404, node(false).receive("gateway","bad","billing",segment,0,null).status)
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM billing_wallet_entry WHERE kind='sale'",Int::class.java))
            // Fail the wallet update itself, after the source cursor and ledger entries have already been prepared.
            pg.db.update("UPDATE billing_wallet SET deleted=true,last_update_time=clock_timestamp() WHERE team_id=?",other)
            assertThrows(IllegalStateException::class.java) {
                node(false).receive("gateway","node-0","billing",segment,0,batches[0])
            }
            assertEquals(404,node(false).receive("gateway","node-0","billing",segment,0,null).status)
            assertEquals(0,pg.db.queryForObject("SELECT count(*) FROM billing_wallet_entry WHERE kind='sale'",Int::class.java))
            assertEquals(4,pg.db.queryForObject("SELECT count(*) FROM billing_request WHERE hold_state='held'",Int::class.java))
            pg.db.update("UPDATE billing_wallet SET deleted=false,last_update_time=clock_timestamp() WHERE team_id=?",other)
            val nodes = listOf(node(true),node(true))
            Executors.newFixedThreadPool(2).use { pool ->
                val futures = batches.mapIndexed { i, bytes -> pool.submit<ReportReceipt> {
                    nodes[i].receive("gateway","node-$i","billing",segment,0,bytes)
                } }
                futures.forEachIndexed { i, f -> assertEquals(ReportReceipt(204,batches[i].size.toLong()),f.get(30,TimeUnit.SECONDS)) }
            }
            for ((i,bytes) in batches.withIndex()) {
                // Lost ACK and overlapping evidence through a different source both have to be harmless.
                assertEquals(204,node(false).receive("gateway","node-$i","billing",segment,0,bytes).status)
                assertEquals(204,node(false).receive("gateway","replay-$i","billing",segment,0,bytes).status)
            }
            val expected = BigDecimal("0.000192")
            for ((i,team) in owners.withIndex()) {
                val id = "customer-order-$i"
                val entries = pg.db.queryForList("SELECT amount FROM billing_wallet_entry WHERE request_id=? AND team_id=? AND kind='sale'",BigDecimal::class.java,id,team)
                assertEquals(0,expected.negate().compareTo(entries.single()))
                assertEquals("settled",pg.db.queryForObject("SELECT hold_state FROM billing_request WHERE request_id=?",String::class.java,id))
            }
            for (team in owners.toSet()) {
                val view = wallets.query.view(team)
                assertEquals(0,BigDecimal.ZERO.compareTo(view.reserved))
                assertEquals(0,(BigDecimal.ONE - expected * BigDecimal.TWO).compareTo(view.balance))
            }
        }
    }
}
