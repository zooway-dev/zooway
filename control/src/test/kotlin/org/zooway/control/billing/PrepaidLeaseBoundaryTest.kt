package org.zooway.control.billing

import org.zooway.common.billing.PrepaidLease
import org.zooway.common.billing.WalletReservation
import org.zooway.common.observability.GatewayRequestId
import org.zooway.control.PostgresFixture
import org.zooway.control.billing.ledger.prepaidLeaseWeek
import org.zooway.control.billing.wallet.WalletFunding
import org.zooway.control.config.PrepaidLeaseSettings
import org.zooway.control.http.ControlProblem
import org.zooway.control.billing.ledger.ledgerParents
import org.zooway.control.pricing.CardVersion
import org.zooway.control.pricing.EndpointVersion
import org.zooway.control.pricing.GroupVersion
import org.zooway.control.pricing.PricingQuery
import org.zooway.control.pricing.Rates
import org.zooway.control.storage.postgresStorage
import java.math.BigDecimal
import java.sql.Timestamp
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset.UTC
import java.time.temporal.TemporalAdjusters
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.web.server.ResponseStatusException

internal class PrepaidLeaseBoundaryTest {
    private class Fixture(val pg: PostgresFixture) {
        val account = BillingLedgerTest.Accounts(pg)
        val key = pg.apiKey(account.team)
        val pricing = PricingQuery(pg.db)
        val wallets = WalletFixture(pg.db, pg.tx, pricing)
        val leases = prepaidLeases(pg.db, pg.tx, pricing, PrepaidLeaseSettings())
        init {
            pg.db.update("UPDATE catalog_model SET context_window=1000,max_output_tokens=100 WHERE id='type'")
            wallets.funding.configure(account.team,"PREPAID","CNY")
            wallets.funding.fund(account.team,UUID.randomUUID(),WalletFunding("CNY",BigDecimal.TEN,"test"),pg.financeActor)
        }

        fun request(at: Instant = Instant.now(), endpoints: List<String> = listOf("A")) =
            WalletReservation.Request(account.team,GatewayRequestId.create(at),account.customer,"openai-chat",endpoints,at,"pod-1",key,16L)
        fun acquire(input: WalletReservation.Request) = leases.acquire(PrepaidLease.Acquire(GatewayRequestId.createUuid(input.acceptedAt()),input))

        fun deliver(at: Instant, grant: PrepaidLease.Grant, input: WalletReservation.Request = request(at)): BigDecimal {
            val id = input.requestId()
            val outcome = account.outcome(id,"one").put("api",input.api()).put("keyId",key.toString())
                .put("attemptCount",1).put("dispatched",true).put("gatewayInstance","pod-1")
                .put("timestamp",at.plusSeconds(2).toString()).put("startedAt",at.toString())
                .put("prepaidLeaseId",grant.leaseId().toString()).put("prepaidLeaseAmount",grant.perRequest().toPlainString())
                .put("prepaidLeaseUsedAt",at.toString())
            val finished = account.finish(id,"one","A",80,20,12).put("startedAt",at.toString()).put("timestamp",at.plusSeconds(1).toString())
            assertTrue(account.events.accept(finished))
            repeat(2) { assertTrue(account.events.accept(outcome)) }
            val debits = pg.db.queryForList("SELECT -amount FROM billing_wallet_entry WHERE kind='sale' AND request_id=?",BigDecimal::class.java,id)
            return requireNotNull(debits.single())
        }

        // This schema belongs to this test. Explicitly listing pg_catalog last lets only these
        // transactions run the real grant/archive SQL against Sunday and Monday on demand.
        fun <T : Any> atDatabaseTime(at: Instant, zone: String, work: () -> T): T = pg.tx.execute {
            pg.db.queryForObject("SELECT set_config('search_path',quote_ident(current_schema())||',pg_catalog',true)",String::class.java)
            pg.db.queryForObject("SELECT set_config('test.lease_clock',?,true)",String::class.java,at.toString())
            pg.db.queryForObject("SELECT set_config('TimeZone',?,true)",String::class.java,zone)
            assertEquals(at,pg.db.queryForObject("SELECT clock_timestamp()",Timestamp::class.java)!!.toInstant())
            work()
        }
    }

    @Test fun `a forced-release Sunday grant can settle a late sale once after restoring its week`() = leased { f ->
        val boundary = LocalDate.now(UTC).with(DayOfWeek.MONDAY).atStartOfDay(UTC).toInstant()
        val sunday = boundary.minusSeconds(5)
        val week = f.pg.prepareLedgerAt(sunday)
        // The fixture's published prices must already apply to this historical Sunday.
        for (table in listOf("pricing_card_version","pricing_endpoint_version","pricing_group_version","pricing_policy_version","pricing_team_terms"))
            f.pg.db.update("UPDATE $table SET effective_at=effective_at-INTERVAL '14 days'")
        f.pg.db.execute("""CREATE FUNCTION clock_timestamp() RETURNS timestamptz LANGUAGE sql STABLE
            AS 'SELECT current_setting(''test.lease_clock'')::timestamptz'""")
        val input = f.request(sunday.plusMillis(1))
        val grant = f.atDatabaseTime(sunday,"Asia/Shanghai") { f.acquire(f.request(sunday)) }
        val returns = leaseReturns(f.pg.db,f.pg.tx)
        val afterGrace = boundary.plusSeconds(3600)
        f.atDatabaseTime(afterGrace,"America/Los_Angeles") { returns.expire() }
        assertEquals(0,f.wallets.query.view(f.account.team).reserved!!.signum())
        val archive = f.pg.postgresStorage()
        f.atDatabaseTime(afterGrace,"America/Los_Angeles") { archive.archive(week,true) }
        val cold = assertThrows(ControlProblem::class.java) { f.deliver(input.acceptedAt(),grant,input) }
        assertEquals("BILLING_WEEK_ARCHIVED",cold.body.properties?.get("code"))
        val suffix = week.toString().replace("-","")
        f.pg.tx.executeWithoutResult {
            for (parent in ledgerParents)
                f.pg.db.execute("ALTER TABLE $parent ATTACH PARTITION ${parent}_w_$suffix FOR VALUES FROM ('$week') TO ('${week.plusWeeks(1)}')")
            f.pg.db.update("UPDATE billing_ledger_week SET archived=false WHERE ledger_week=?",week)
        }
        repeat(2) { assertEquals(0,BigDecimal("0.00006144").compareTo(f.deliver(input.acceptedAt(),grant,input))) }
        assertEquals(0,grant.perRequest().compareTo(f.pg.db.queryForObject(
            "SELECT transferred FROM billing_prepaid_lease WHERE ledger_week=? AND id=?",BigDecimal::class.java,week,grant.leaseId())))
        val wallet = f.wallets.query.view(f.account.team)
        assertEquals(0,wallet.reserved!!.signum())
        assertEquals(0,BigDecimal("9.99993856").compareTo(wallet.balance))
    }

    private fun leased(test: (Fixture) -> Unit) {
        val previous = System.setProperty("control.prepaid.reserve.mode","leased")
        try { PostgresFixture.open().retainingOnFailure { test(Fixture(it)) } }
        finally {
            if (previous == null) System.clearProperty("control.prepaid.reserve.mode")
            else System.setProperty("control.prepaid.reserve.mode",previous)
        }
    }

    @Test fun `UTC Monday ends the block and archive waits for the former week's unconfirmed money`() = leased { f ->
        val boundary = LocalDate.now(UTC).with(TemporalAdjusters.next(DayOfWeek.MONDAY)).atStartOfDay(UTC).toInstant()
        val sunday = boundary.minusSeconds(3)
        val oldWeek = f.pg.prepareLedgerAt(sunday)
        f.pg.prepareLedgerAt(boundary)
        f.pg.db.execute("""CREATE FUNCTION clock_timestamp() RETURNS timestamptz LANGUAGE sql STABLE
            AS 'SELECT current_setting(''test.lease_clock'')::timestamptz'""")
        val oldRequest = f.request(sunday)
        val old = f.atDatabaseTime(sunday,"America/Los_Angeles") { f.acquire(oldRequest) }
        assertEquals(boundary,old.validUntil())
        assertEquals(oldWeek, prepaidLeaseWeek(old.leaseId()))
        val fresh = f.atDatabaseTime(boundary,"Asia/Shanghai") {
            assertEquals("strict",f.acquire(oldRequest).decision())
            val next = f.request(boundary)
            // Reusing the exact old grant ID in another UTC week must not freeze a second block.
            assertEquals("strict", f.leases.acquire(PrepaidLease.Acquire(old.leaseId(),next)).decision())
            assertEquals(2L, f.leases.metrics().getValue("prepaid_lease_strict_week_boundary_total"))
            val capped = prepaidLeases(f.pg.db,f.pg.tx,f.pricing,PrepaidLeaseSettings(teamCap=old.amount()))
            assertEquals("strict", capped.acquire(PrepaidLease.Acquire(GatewayRequestId.createUuid(boundary),next)).decision())
            f.acquire(next)
        }
        assertEquals(boundary.plusSeconds(60),fresh.validUntil())
        val archive = f.pg.postgresStorage()
        val refused = assertThrows(ControlProblem::class.java) {
            f.atDatabaseTime(boundary,"America/Los_Angeles") { archive.archive(oldWeek,true) }
        }
        assertEquals("LEDGER_ARCHIVE_BLOCKED",refused.body.properties?.get("code"))
        assertTrue(refused.body.properties?.get("reasons").toString().contains("prepaid_lease"))
        val returns = leaseReturns(f.pg.db,f.pg.tx)
        val oldReturn = PrepaidLease.Heartbeat("pod-1",listOf(PrepaidLease.Returned(old.leaseId(),old.amount())))
        repeat(2) { returns.heartbeat(oldReturn) }
        val archived = f.atDatabaseTime(boundary,"Asia/Shanghai") { archive.archive(oldWeek,true) }
        assertEquals("detached",archived["state"])
        assertEquals(0,fresh.amount().compareTo(f.wallets.query.view(f.account.team).reserved!!))
        val cold = assertThrows(ControlProblem::class.java) { returns.heartbeat(oldReturn) }
        assertEquals("BILLING_WEEK_ARCHIVED",cold.body.properties?.get("code"))
    }

    @Test fun `an immediate published discount changes the new grant and preserves the old contract on actual settlement`() = leased { f ->
        val old = f.acquire(f.request())
        f.account.prices.group("S",GroupVersion(BigDecimal("0.4")))
        val revised = f.acquire(f.request())
        assertEquals(0,(old.perRequest()*BigDecimal.TWO).compareTo(revised.perRequest()))
        val used = revised.serverTime().plusMillis(1)
        assertTrue(used.isBefore(old.validUntil()))
        assertEquals(0,BigDecimal("0.00006144").compareTo(f.deliver(used,old)))
        assertEquals(0,BigDecimal("0.00012288").compareTo(f.deliver(used,revised)))
    }

    @Test fun `a new schedule cannot slip past an uncommitted grant or postpone unrelated price changes`() = leased { f ->
        val minted = CountDownLatch(1)
        val commit = CountDownLatch(1)
        val at = Instant.now().plusSeconds(30).truncatedTo(java.time.temporal.ChronoUnit.MICROS)
        val discount = GroupVersion(BigDecimal("0.4"),at)
        val held = Executors.newFixedThreadPool(2).use { pool ->
            val grant = pool.submit<PrepaidLease.Grant> {
                f.pg.tx.execute {
                    val g = f.acquire(f.request())
                    minted.countDown()
                    check(commit.await(8,TimeUnit.SECONDS))
                    g
                }
            }
            assertTrue(minted.await(5,TimeUnit.SECONDS))
            val publish = pool.submit<ControlProblem> {
                assertThrows(ControlProblem::class.java) { f.account.prices.group("S",discount) }
            }
            try {
                fun waiting() = f.pg.db.queryForObject("""SELECT EXISTS(SELECT FROM pg_locks WHERE locktype='advisory'
                    AND classid='pricing_policy_version'::regclass::oid AND objid=0 AND NOT granted)""",Boolean::class.java)==true
                val deadline = System.nanoTime()+TimeUnit.SECONDS.toNanos(5)
                while (!waiting() && System.nanoTime()<deadline) Thread.sleep(5)
                assertTrue(waiting(),"the publisher should wait for the grant to commit")
            } finally { commit.countDown() }
            val g = grant.get(5,TimeUnit.SECONDS)
            val error = publish.get(5,TimeUnit.SECONDS)
            assertEquals(409,error.statusCode.value())
            assertEquals("PREPAID_LEASE_PRICE_WINDOW",error.body.properties?.get("code"))
            assertEquals(g.validUntil().toString(),error.body.properties?.get("earliestEffectiveAt"))
            g
        }
        val card = CardVersion("CNY",Rates(BigDecimal.ONE,BigDecimal.TEN,BigDecimal.TEN),effectiveAt=at)
        assertEquals(held.validUntil().toString(),assertThrows(ControlProblem::class.java) {
            f.account.prices.card("buy",card)
        }.body.properties?.get("earliestEffectiveAt"))
        assertEquals(at,f.account.prices.card("other-card",card).effectiveAt)
        assertEquals(at,f.account.prices.group("other-group",discount).effectiveAt)
        assertEquals(at,f.account.prices.endpoint("B","SALE",EndpointVersion(cardId="buy",effectiveAt=at)).effectiveAt)
        assertEquals(held.validUntil(),f.account.prices.group("S",discount.copy(effectiveAt=held.validUntil())).effectiveAt)
    }

    @Test fun `different candidate currencies cannot draw on one balance`() = leased { f ->
        val unit = BigDecimal.ONE
        f.account.prices.card("usd-card", CardVersion("USD",Rates(unit,unit,unit)))
        f.account.prices.endpoint("B","SALE", EndpointVersion(cardId="usd-card"))
        val mismatch = assertThrows(ResponseStatusException::class.java) { f.acquire(f.request(endpoints=listOf("A","B"))) }
        assertEquals(503,mismatch.statusCode.value())
        val foreign = f.request(endpoints=listOf("B"))
        assertEquals("strict",f.acquire(foreign).decision())
        assertEquals(503,assertThrows(ResponseStatusException::class.java) { f.wallets.admission.reserve(foreign) }.statusCode.value())
        assertEquals(0,BigDecimal.ZERO.compareTo(f.wallets.query.view(f.account.team).reserved!!))
        assertEquals("CNY",f.acquire(f.request()).currency())
    }
}
