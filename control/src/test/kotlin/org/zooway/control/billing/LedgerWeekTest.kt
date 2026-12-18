package org.zooway.control.billing

import org.zooway.common.billing.WalletReservation
import org.zooway.common.observability.GatewayRequestId
import org.zooway.control.PostgresFixture
import org.zooway.control.billing.ledger.billingWeek
import org.zooway.control.billing.ledger.dirtyRateBuckets
import org.zooway.control.billing.ledger.openBillingRequest
import org.zooway.control.billing.reports.historyWeeks
import org.zooway.control.billing.wallet.WalletFunding
import org.zooway.control.config.InferenceRetention
import org.zooway.control.customerrate.CustomerRateRepo
import org.zooway.control.http.ControlProblem
import org.zooway.control.billing.ledger.ledgerParents
import org.zooway.control.observability.fixture.inferenceRecords
import org.zooway.control.observability.fixture.reportIngestion
import org.zooway.control.observability.fixture.requestArchives
import org.zooway.control.observability.fixture.traceService
import org.zooway.control.pricing.PricingQuery
import java.math.BigDecimal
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

internal class LedgerWeekTest {
    @Test fun `local dates across DST and ISO year boundaries find exactly the original UTC weeks`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val days = listOf(Triple("America/Los_Angeles","2026-03-08",23L),
                Triple("America/Los_Angeles","2026-11-01",25L), Triple("Asia/Shanghai","2026-11-02",24L),
                Triple("Asia/Shanghai","2025-12-29",24L))
            for ((zone, date, hours) in days) {
                val local = LocalDate.parse(date)
                val tz = java.time.ZoneId.of(zone)
                val from = local.atStartOfDay(tz).toInstant()
                val to = local.plusDays(1).atStartOfDay(tz).toInstant()
                assertEquals(hours, Duration.between(from,to).toHours())
                val window = org.zooway.control.http.HistoryWindow(from,to)
                pg.tx.executeWithoutResult {
                    pg.db.queryForObject("SELECT set_config('TimeZone',?,true)",String::class.java,zone)
                    val instants = listOf(from.minusMillis(1),from,to.minusMillis(1),to)
                    val ids = instants.map(GatewayRequestId::create)
                    for ((id,at) in ids.zip(instants)) {
                        val week = at.atZone(UTC).toLocalDate().with(java.time.DayOfWeek.MONDAY)
                        org.zooway.control.maintenance.prepareLedgerWeek(pg.db,pg.tx,week)
                        assertEquals(week,pg.db.queryForObject("SELECT billing_uuid_week(?)",LocalDate::class.java,id))
                        assertEquals(week,pg.db.openBillingRequest(id,at))
                    }
                    val rows = pg.db.queryForList("""SELECT request_id FROM billing_request WHERE ledger_week IN ${pg.db.historyWeeks(window)}
                        AND request_id=ANY(?) AND first_seen_at>=? AND first_seen_at<? ORDER BY first_seen_at""",
                        String::class.java,ids.toTypedArray(),window.fromSql,window.toSql)
                    assertEquals(ids.subList(1,3),rows)
                }
            }
        }
    }

    @Test fun `dirty bucket acknowledgement cannot hide late usage and routing retains the newest sixteen unique samples`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val now = java.time.Instant.now()
            val bucket = now.epochSecond / 10 - 600
            val history = org.zooway.control.observability.traffic.CustomerRateHistoryQuery(pg.db)
            pg.tx.executeWithoutResult { pg.db.dirtyRateBuckets(listOf(bucket,bucket)) }
            val sent = history.dirtyVersions(bucket,bucket+1)
            assertEquals(mapOf(bucket to 1L), sent)
            pg.tx.executeWithoutResult { pg.db.dirtyRateBuckets(listOf(bucket)) }
            CustomerRateRepo(pg.db).confirmVersions(sent)
            val late = history.dirtyVersions(bucket,bucket+1)
            assertEquals(mapOf(bucket to 2L),late)
            assertTrue(bucket in history.exportWindows(bucket,bucket+100,bucket+200))
            CustomerRateRepo(pg.db).confirmVersions(late)
            assertTrue(history.dirtyVersions(bucket,bucket+1).isEmpty())
            val a = BillingLedgerTest.Accounts(pg)
            for (i in 0..20) {
                val event = a.finish("sample-$i","one","B",1,2,3).put("timestamp",now.minusSeconds((21-i).toLong()).toString())
                    .put("ttftMs",i).put("channelCompleted",true).put("api","openai-chat")
                repeat(2) { a.events.accept(event) }
            }
            val samples = pg.db.queryForList("""SELECT (v->>1)::int FROM routing_ttft_recent
                CROSS JOIN LATERAL jsonb_array_elements(samples) v WHERE endpoint_id='B' AND api='openai-chat'""",Int::class.java)
            assertEquals((20 downTo 5).toList(),samples)
        }
    }

    @Test fun `two controls resolve an opaque reference at the week boundary to the same week`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val start = LocalDate.now(UTC).with(java.time.DayOfWeek.MONDAY).atStartOfDay(UTC).toInstant()
            val firstSeen = listOf(start.minusMillis(1), start)
            val barrier = CyclicBarrier(2)
            val ref = UUID.randomUUID().toString()
            fun resolveWeek(at: Instant) = pg.tx.execute {
                barrier.await(10,TimeUnit.SECONDS)
                pg.db.billingWeek("funding",ref,at)
            }
            Executors.newFixedThreadPool(2).use { workers ->
                val writers = firstSeen.map { at -> workers.submit<LocalDate> { resolveWeek(at) } }
                assertEquals(1,writers.map { it.get(15,TimeUnit.SECONDS) }.distinct().size)
            }
            assertEquals(1,pg.db.queryForObject("SELECT count(*) FROM billing_reference_week WHERE reference=?",Int::class.java,ref))
            val account = BillingLedgerTest.Accounts(pg)
            val wallets = WalletFixture(pg.db,pg.tx,PricingQuery(pg.db))
            wallets.funding.configure(account.team,"PREPAID","CNY")
            val funding = WalletFunding("CNY",BigDecimal("1.01234567890123456789"),"bank")
            repeat(2) { wallets.funding.fund(account.team,UUID.fromString(ref),funding,pg.financeActor) }
            assertEquals(0,funding.amount.compareTo(wallets.query.view(account.team).balance))
            assertEquals(1,pg.db.queryForObject("SELECT count(*) FROM billing_wallet_entry WHERE reference=?",Int::class.java,ref))
        }
    }

    @Test fun `late usage lands in the original week and a cold week holds the source cursor until restore`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val account = BillingLedgerTest.Accounts(pg)
            val week = LocalDate.now(UTC).with(java.time.DayOfWeek.MONDAY).minusWeeks(1)
            val id = GatewayRequestId.create(week.plusWeeks(1).atStartOfDay(UTC).toInstant().minusMillis(1))
            assertEquals(week,pg.db.queryForObject("SELECT billing_uuid_week(?)",LocalDate::class.java,id))
            val wallets = WalletFixture(pg.db,pg.tx,PricingQuery(pg.db))
            pg.db.update("UPDATE catalog_model SET context_window=10000,max_output_tokens=1000 WHERE id='type'")
            wallets.funding.configure(account.team,"PREPAID","CNY")
            wallets.funding.fund(account.team,UUID.randomUUID(),WalletFunding("CNY",BigDecimal.ONE,"setup"),pg.financeActor)
            val input = WalletReservation.Request(account.team,id,account.customer,"openai-chat",listOf("B"),account.accepted,"pod",null)
            repeat(2) { assertTrue(wallets.admission.reserve(input).prepaid()) }
            account.events.accept(account.outcome(id,"one"))
            val history = InferenceRetention(Duration.ofDays(30))
            fun node() = reportIngestion(pg.db,pg.tx,pg.mapper,traceService(pg.db,pg.mapper),
                pg.billingEvents()::acceptBatch,inferenceRecords(pg.db,pg.mapper,history,pg.tx),pg.requestHistory(),requestArchives(pg.db,history,pg.tx))
            val segment = "a".repeat(64)
            val bytes = (account.finish(id,"one","B",4,6,5).toString()+"\n").toByteArray()
            // Exercise simultaneous reports after both Control nodes have finished their startup DDL.
            val first = node()
            val second = node()
            fun post(pod: String) = (if (pod == "two") second else first).receive("protocol",pod,"billing",segment,0,bytes)
            val barrier = CyclicBarrier(2)
            Executors.newFixedThreadPool(2).use { pool ->
                val pending = listOf("one","two").map { pod -> pool.submit<Int> { barrier.await(10,TimeUnit.SECONDS); post(pod).status } }
                assertEquals(listOf(204,204),pending.map { it.get(20,TimeUnit.SECONDS) })
            }
            val charge = pg.db.queryForObject("SELECT -amount FROM billing_wallet_entry WHERE request_id=? AND ledger_week=?",BigDecimal::class.java,id,week)!!
            assertTrue(charge.signum()>0)
            assertEquals(0,(BigDecimal.ONE-charge).compareTo(wallets.query.view(account.team).balance))
            assertEquals(0,requireNotNull(wallets.query.view(account.team).reserved).signum())
            assertEquals(0,pg.db.queryForObject("SELECT count(*) FROM billing_reference_week WHERE reference=?",Int::class.java,id))
            val suffix = week.toString().replace("-","")
            // The operator's preflight and carry are covered in billing_week_archive.py; exercise the actual upload transaction here.
            pg.tx.executeWithoutResult {
                pg.db.update("UPDATE billing_ledger_week SET archived=true WHERE ledger_week=?",week)
                for (p in ledgerParents) pg.db.execute("ALTER TABLE $p DETACH PARTITION ${p}_w_$suffix")
            }
            val error = assertThrows(ControlProblem::class.java) { post("recovered-source") }
            assertEquals("BILLING_WEEK_ARCHIVED",error.body.properties?.get("code"))
            assertEquals(404,first.receive("protocol","recovered-source","billing",segment,0,null).status)
            pg.tx.executeWithoutResult {
                for (p in ledgerParents) pg.db.execute("ALTER TABLE $p ATTACH PARTITION ${p}_w_$suffix FOR VALUES FROM ('$week') TO ('${week.plusWeeks(1)}')")
                pg.db.update("UPDATE billing_ledger_week SET archived=false WHERE ledger_week=?",week)
            }
            repeat(2) { assertEquals(bytes.size.toLong(),post("recovered-source").offset) }
            for (p in listOf("billing_request","billing_attempt","billing_wallet_entry"))
                assertEquals(1,pg.db.queryForObject("SELECT count(*) FROM $p WHERE request_id=? AND ledger_week=?",Int::class.java,id,week))
            assertEquals(0,(BigDecimal.ONE-charge).compareTo(wallets.query.view(account.team).balance))
        }
    }
}
