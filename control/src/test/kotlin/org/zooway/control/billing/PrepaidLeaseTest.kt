package org.zooway.control.billing

import org.zooway.common.billing.PrepaidLease
import org.zooway.common.billing.WalletReservation
import org.zooway.common.observability.GatewayRequestId
import org.zooway.control.PostgresFixture
import org.zooway.control.billing.lease.PrepaidLeaseService
import org.zooway.control.billing.ledger.prepaidLeaseWeek
import org.zooway.control.billing.wallet.WalletFunding
import org.zooway.control.config.PrepaidLeaseSettings
import org.zooway.control.http.ControlProblem
import org.zooway.control.pricing.PricingQuery
import org.zooway.control.pricing.TeamVersion
import org.zooway.control.slots.runtimeSlots
import java.math.BigDecimal
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException

internal class PrepaidLeaseTest {
    private class Fixture(val pg: PostgresFixture) {
        val account = BillingLedgerTest.Accounts(pg)
        val pricing = PricingQuery(pg.db)
        val wallets = WalletFixture(pg.db,pg.tx,pricing)
        val returns = leaseReturns(pg.db,pg.tx)
        val holder = "gateway-boot-1"
        val team = account.team
        val key = pg.apiKey(team)
        init {
            pg.db.update("UPDATE catalog_model SET context_window=1000,max_output_tokens=100 WHERE id='type'")
            fund(team)
        }
        fun fund(id: UUID) {
            wallets.funding.configure(id,"PREPAID","CNY")
            wallets.funding.fund(id,UUID.randomUUID(),WalletFunding("CNY",BigDecimal.TEN,"test"),pg.financeActor)
        }
        fun input(t: UUID=team,k: UUID=key,node: String=holder, now: Instant=Instant.now(), bytes: Long? = null) =
            WalletReservation.Request(t,GatewayRequestId.create(now),account.customer,"openai-chat",listOf("B","A"),now,node,k,16L,bytes)
        val unit get() = pricing.prepaidChatQuote(team,account.customer,"openai-chat",listOf("A","B"),Instant.now(),16L).amount
        fun leases(podCap: BigDecimal=BigDecimal.ZERO) = prepaidLeases(pg.db,pg.tx,pricing,
            PrepaidLeaseSettings(teamCap=unit*8.toBigDecimal(),podCap=podCap,minRequests=2,initialRequests=8,maxRequests=8))
        fun issued(l: PrepaidLeaseService, input: WalletReservation.Request=input()) =
            l.acquire(PrepaidLease.Acquire(GatewayRequestId.createUuid(input.acceptedAt()),input))
        fun outcome(input: WalletReservation.Request, grant: PrepaidLease.Grant) =
            account.outcome(input.requestId(),"one").put("api","chat/completions").put("attemptCount",1).put("dispatched",true)
                .put("keyId",input.keyId().toString()).put("gatewayInstance",input.gatewayInstance()).put("startedAt",input.acceptedAt().toString())
                .put("prepaidLeaseId",grant.leaseId().toString()).put("prepaidLeaseAmount",grant.perRequest().toPlainString())
                .put("prepaidLeaseUsedAt",grant.serverTime().plusMillis(1).toString())
    }

    private fun fixture(dataOnly: Boolean, block: (Fixture)->Unit) {
        val previous=System.getProperty("control.prepaid.reserve.mode")
        System.setProperty("control.prepaid.reserve.mode","leased")
        try {
            val pg = if (dataOnly) PostgresFixture.dml() else PostgresFixture.open()
            pg.retainingOnFailure { block(Fixture(it)) }
        } finally {
            if (previous==null) System.clearProperty("control.prepaid.reserve.mode") else System.setProperty("control.prepaid.reserve.mode",previous)
        }
    }

    private fun same(expected: BigDecimal,actual: BigDecimal?) = assertEquals(0,expected.compareTo(requireNotNull(actual)))
    private fun <T> together(a: ()->T,b: ()->T): List<T> = Executors.newFixedThreadPool(2).use { pool ->
        pool.invokeAll(listOf(Callable(a),Callable(b))).map { it.get() }
    }

    @Test fun flashCapsMatchStrictAndLeasedHolds() = fixture(dataOnly = true) { f ->
        val leases = prepaidLeases(f.pg.db, f.pg.tx, f.pricing,
            PrepaidLeaseSettings(teamCap = BigDecimal.TEN, minRequests = 2, initialRequests = 2, maxRequests = 2))
        for ((maximum, default) in listOf(393216L to 8192L, 131072L to 16384L)) {
            f.pg.db.update("UPDATE catalog_model SET context_window=1000000,max_output_tokens=? WHERE id='type'", maximum)
            for (limit in listOf(default, 32000L, maximum + 1)) {
                val request = f.input(bytes = 286).withOutputLimit(limit)
                val allowed = minOf(limit, maximum)
                val amount = BigDecimal("0.00000096") * (414 + 2 * allowed).toBigDecimal()
                val strict = f.wallets.admission.reserve(request)
                assertEquals(allowed, strict.maxOutputTokens())
                same(amount, strict.amount())
                val leased = f.issued(leases, request)
                assertEquals("leased", leased.decision())
                assertEquals(allowed, leased.maxOutputTokens())
                same(amount, leased.perRequest())
                same(amount, leases.acquire(PrepaidLease.Acquire(leased.leaseId(), request)).perRequest())
                assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException::class.java) {
                    leases.acquire(PrepaidLease.Acquire(leased.leaseId(), request.withOutputLimit(limit + 1)))
                }.statusCode)
            }
        }
    }

    @Test fun leaseReplayCannotExpandChatInput() = fixture(dataOnly = true) { f ->
        val leases = f.leases()
        val short = f.input(bytes = 286)
        val grant = f.issued(leases, short)
        assertEquals("leased", grant.decision())
        same(BigDecimal("0.00042816"), grant.perRequest())
        val replay = leases.acquire(PrepaidLease.Acquire(grant.leaseId(), short))
        same(grant.perRequest(), replay.perRequest())
        val long = f.input(bytes = 2000)
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException::class.java) {
            leases.acquire(PrepaidLease.Acquire(grant.leaseId(), long))
        }.statusCode)
        val capped = f.issued(leases, long)
        same(f.unit, capped.perRequest())
        same(f.unit, leases.acquire(PrepaidLease.Acquire(capped.leaseId(), long)).perRequest())
        assertEquals(414L, f.pg.db.queryForObject("SELECT max_input FROM billing_prepaid_lease WHERE id=?",
            Long::class.java, grant.leaseId()))
    }

    @Test fun `slot successor cannot return predecessor blocks and last week still settles by original lease ID`() = fixture(dataOnly = false) { f ->
        val pg = f.pg
        val slots = pg.runtimeSlots(1)
        val pool = org.zooway.common.slots.SlotPool("billing","gateway")
        fun boot() = org.zooway.common.slots.SlotBoot(pool,UUID.randomUUID(),UUID.randomUUID().toString())
        val old = requireNotNull(slots.acquire(boot()))
        val request = f.input(node=old.holder())
        val id = GatewayRequestId.createUuid(request.acceptedAt())
        val grant = f.leases().acquire(PrepaidLease.Acquire(id,request,old.epoch,old.fence()))
        assertEquals("leased",grant.decision())
        assertEquals(old.epoch,pg.db.queryForObject("SELECT holder_epoch FROM billing_prepaid_lease WHERE id=?",Long::class.java,id))
        val past = request.acceptedAt().minusSeconds(7*86400)
        val week = pg.prepareLedgerAt(past)
        val previousId = GatewayRequestId.createUuid(past)
        pg.db.update("UPDATE billing_prepaid_lease SET ledger_week=?,id=?,last_update_time=clock_timestamp() WHERE id=?",week,previousId,id)
        val history = listOf(PrepaidLease.Returned(previousId,grant.amount()))
        val oldReturn = PrepaidLease.Heartbeat(old.holder(),history,old.epoch,old.fence())
        f.returns.heartbeat(oldReturn)
        f.returns.heartbeat(oldReturn)
        same(BigDecimal.ZERO,f.wallets.query.view(f.team).reserved)
        val done = org.zooway.common.slots.SlotManifest(old,emptyList())
        slots.prepare(done)
        slots.finish(done)
        val next = requireNotNull(slots.acquire(boot()))
        assertThrows(org.springframework.web.server.ResponseStatusException::class.java) { f.returns.heartbeat(oldReturn) }
        assertThrows(org.springframework.web.server.ResponseStatusException::class.java) {
            f.returns.heartbeat(PrepaidLease.Heartbeat(next.holder(),history,next.epoch,next.fence()))
        }
        assertThrows(org.springframework.web.server.ResponseStatusException::class.java) {
            f.leases().acquire(PrepaidLease.Acquire(id,request))
        }
        same(grant.amount(),pg.db.queryForObject("SELECT released FROM billing_prepaid_lease WHERE ledger_week=? AND id=?",
            BigDecimal::class.java,week,previousId))
    }

    @Test fun `one terminal batch transfers only distinct first outcomes on a shared lease`() = fixture(dataOnly = true) { f ->
        val block = f.issued(f.leases())
        val inputs = List(4) { f.input() }
        val reports = inputs.map { f.outcome(it,block) }
        val finished = inputs.map { f.account.finish(it.requestId(),"one","A",1,4,1).put("startedAt",it.acceptedAt().toString()) }
        assertTrue(f.account.events.acceptBatch(finished))
        repeat(2) { assertTrue(f.account.events.acceptBatch(reports+listOf(reports.first()))) }
        fun transferred() = f.pg.db.queryForObject("""SELECT transferred FROM billing_prepaid_lease
            WHERE ledger_week=? AND id=?""",BigDecimal::class.java,prepaidLeaseWeek(block.leaseId()),block.leaseId())
        val spent = block.perRequest() * inputs.size.toBigDecimal()
        same(spent,transferred())
        assertEquals(4,f.pg.db.queryForObject("SELECT count(*) FROM billing_wallet_entry WHERE kind='sale'",Int::class.java))
        val conflict = reports.first().deepCopy().put("prepaidLeaseAmount","111")
        assertTrue(f.account.events.acceptBatch(listOf(reports.first(),conflict)))
        same(spent,transferred())
        assertEquals("conflicting_records", f.pg.db.queryForObject("SELECT sale_status FROM billing_request WHERE request_id=?",
            String::class.java,inputs.first().requestId()))
        assertEquals(4,f.pg.db.queryForObject("SELECT count(*) FROM billing_wallet_entry WHERE kind='sale'",Int::class.java))
    }

    @Test fun `four concurrent leases settle one wallet once when each receipt is replayed`() = fixture(dataOnly = true) { f ->
        val leases = f.leases()
        val blocks = (0 until 4).map { lane ->
            val input = f.input(node="pod-$lane")
            val id = generateSequence { GatewayRequestId.createUuid(input.acceptedAt()) }
                .first { Math.floorMod(it.toString().hashCode(),4) == lane }
            leases.acquire(PrepaidLease.Acquire(id,input))
        }
        val inputs = blocks.indices.map { lane -> List(4) { f.input(node="pod-$lane") } }
        val ready = java.util.concurrent.CyclicBarrier(4)
        Executors.newFixedThreadPool(4).use { pool ->
            val jobs = blocks.mapIndexed { lane, block -> pool.submit {
                val receiver = f.pg.billingEvents()
                val finishes = inputs[lane].map { f.account.finish(it.requestId(),"one","A",1,4,1).put("startedAt",it.acceptedAt().toString()) }
                val outcomes = inputs[lane].map { f.outcome(it,block) }
                ready.await(10,java.util.concurrent.TimeUnit.SECONDS)
                val batch = if (lane % 2 == 0) finishes + outcomes else outcomes + finishes
                repeat(2) { assertTrue(receiver.acceptBatch(batch)) }
            } }
            jobs.forEach { it.get(30,java.util.concurrent.TimeUnit.SECONDS) }
        }
        for ((lane,block) in blocks.withIndex()) {
            val used = block.perRequest() * inputs[lane].size.toBigDecimal()
            same(used,f.pg.db.queryForObject("SELECT transferred FROM billing_prepaid_lease WHERE ledger_week=? AND id=?",
                BigDecimal::class.java,prepaidLeaseWeek(block.leaseId()),block.leaseId()))
            f.returns.heartbeat(PrepaidLease.Heartbeat("pod-$lane",listOf(PrepaidLease.Returned(block.leaseId(),block.amount()-used))))
        }
        assertEquals(16, f.pg.db.queryForObject("SELECT count(DISTINCT reference) FROM billing_wallet_entry WHERE kind='sale'", Int::class.java))
        assertEquals(16, f.pg.db.queryForObject("SELECT count(*) FROM billing_wallet_entry WHERE kind='sale'", Int::class.java))
        same(BigDecimal.ZERO,f.wallets.query.view(f.team).reserved)
    }

    @Test fun `full team A leaves same Pod capacity for team B and only an explicit machine fuse is shared`() = fixture(dataOnly = true) { f ->
        val b=UUID.randomUUID()
        f.pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'second team')",b)
        f.account.prices.team(b,TeamVersion("S"))
        f.fund(b)
        val kb=f.pg.apiKey(b)
        val l=f.leases()
        val a=f.issued(l)
        same(f.unit*8.toBigDecimal(),a.amount())
        val grants=together({ f.issued(l) },{ f.issued(l,f.input(b,kb)) })
        assertEquals(listOf("strict","leased"),grants.map { it.decision() })
        assertEquals("team_cap",grants.first().strictReason())
        assertEquals(1L, l.metrics().getValue("prepaid_lease_strict_team_cap_total"))
        same(a.amount(),f.wallets.query.view(f.team).reserved)
        same(a.amount(),f.wallets.query.view(b).reserved)
        val insured=f.leases(a.amount())
        assertEquals("leased",f.issued(insured,f.input(node="other-pod")).decision())
        assertEquals("strict",f.issued(insured,f.input(b,kb,"other-pod")).decision())
        assertEquals(1L, insured.metrics().getValue("prepaid_lease_strict_pod_cap_total"))
        assertEquals(0L, insured.metrics().getValue("prepaid_lease_strict_team_cap_total"))
    }

    @Test fun `closed grant replay and a fresh low balance each count their own strict decision`() = fixture(dataOnly = true) { f ->
        val leases = f.leases()
        val request = f.input()
        val grant = f.issued(leases,request)
        f.returns.heartbeat(PrepaidLease.Heartbeat(f.holder, listOf(PrepaidLease.Returned(grant.leaseId(),grant.amount()))))
        assertEquals("strict", leases.acquire(PrepaidLease.Acquire(grant.leaseId(),request)).decision())
        f.pg.db.update("UPDATE billing_wallet SET balance=? WHERE team_id=?", f.unit, f.team)
        assertEquals("strict", f.issued(leases).decision())
        val metrics = leases.metrics()
        assertEquals(1L, metrics.getValue("prepaid_lease_strict_repeat_closed_total"))
        assertEquals(1L, metrics.getValue("prepaid_lease_strict_low_balance_total"))
        assertEquals(2L, metrics.values.sum())
    }

    @Test fun `recall commits before 503 and two Controls can return a sealed balance only once`() = fixture(dataOnly = true) { f ->
        val l=f.leases()
        val command=PrepaidLease.Acquire(GatewayRequestId.createUuid(Instant.now()),f.input())
        val grants=together({ l.acquire(command) },{ l.acquire(command) })
        val g=grants.first()
        assertEquals(g.leaseId(),grants.last().leaseId())
        same(g.amount(),f.wallets.query.view(f.team).reserved)
        f.pg.db.update("UPDATE billing_wallet SET balance=reserved WHERE team_id=?",f.team)
        assertEquals(PrepaidLease.RECALL_PENDING,assertThrows(ControlProblem::class.java) {
            f.issued(l,f.input(node="second-pod"))
        }.body.properties!!["code"])
        assertEquals(listOf(g.leaseId()),f.returns.heartbeat(PrepaidLease.Heartbeat(f.holder,emptyList())).recall())
        val back=PrepaidLease.Heartbeat(f.holder,listOf(PrepaidLease.Returned(g.leaseId(),g.amount())))
        together({ f.returns.heartbeat(back) },{ f.returns.heartbeat(back) })
        same(BigDecimal.ZERO,f.wallets.query.view(f.team).reserved)
        assertEquals("leased",f.issued(l,f.input(node="second-pod")).decision())
    }

    @Test fun `switch to strict stops issuance and pending published prices truncate existing quote`() = fixture(dataOnly = true) { f ->
        val l=f.leases()
        val cut=Instant.now().plusSeconds(32).truncatedTo(java.time.temporal.ChronoUnit.MICROS)
        f.pg.db.update("""INSERT INTO pricing_group_version(version_id,group_id,discount,effective_at)
            VALUES (?,'S',0.1,?)""",UUID.randomUUID(),Timestamp.from(cut))
        val g=f.issued(l)
        assertEquals(cut,g.validUntil())
        f.wallets.funding.configure(f.team,null,prepaidReserveMode="strict")
        assertEquals("strict",f.issued(l).decision())
        assertTrue(g.leaseId() in f.returns.heartbeat(PrepaidLease.Heartbeat(f.holder,emptyList())).recall())
        f.wallets.funding.configure(f.team,null,prepaidReserveMode="inherit")
        f.pg.db.update("UPDATE account_api_key SET tpm_limit=100 WHERE id=?",f.key)
        assertEquals("strict",f.issued(l).decision())
        assertEquals(2L, l.metrics().getValue("prepaid_lease_strict_ineligible_total"))
    }

    @Test fun `two Controls settle two forced wallets in opposite request order`() = fixture(dataOnly = false) { f ->
        val other = UUID.randomUUID()
        f.pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'second')",other)
        f.account.prices.team(other,TeamVersion("S"))
        f.fund(other)
        val secondKey = f.pg.apiKey(other)
        val leases = f.leases()
        val first = f.issued(leases)
        val second = f.issued(leases,f.input(other,secondKey))
        f.pg.db.update("UPDATE billing_prepaid_lease SET recover_at=clock_timestamp()-interval '1 second'")
        f.returns.expire()
        val start = maxOf(first.serverTime(),second.serverTime())
        val grants = listOf(first,second,second,first)
        val inputs = grants.mapIndexed { i,g ->
            val at = start.plusMillis(i+1L)
            if (g==first) f.input(now=at) else f.input(other,secondKey,now=at)
        }
        val outcomes = inputs.zip(grants).map { (i,g) -> f.outcome(i,g).put("teamId",i.teamId().toString()) }
        assertTrue(f.account.events.acceptBatch(outcomes))
        val finishes = inputs.map { f.account.finish(it.requestId(),"one","A",80,20,12).put("startedAt",it.acceptedAt().toString()) }
        // Delay the first debit of each real transaction while its wallet row is locked. Without
        // prelocking by owner, the two batches hold A/B and go on to request B/A.
        f.pg.db.execute("""CREATE FUNCTION stretch_first_debit() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN IF coalesce(current_setting('fixture.first_debit',true),'')='' THEN
              PERFORM set_config('fixture.first_debit','yes',true); PERFORM pg_sleep(0.4);
            END IF; RETURN NEW; END $$""")
        f.pg.db.execute("""CREATE TRIGGER stretch_first_debit AFTER UPDATE ON billing_wallet
            FOR EACH ROW EXECUTE FUNCTION stretch_first_debit()""")
        val startBoth = java.util.concurrent.CyclicBarrier(2)
        val right = f.pg.billingEvents()
        val results = together({ startBoth.await(); f.account.events.acceptBatch(finishes.take(2)) },
            { startBoth.await(); right.acceptBatch(finishes.drop(2)) })
        assertEquals(listOf(true,true),results)
        assertTrue(right.acceptBatch(finishes))
        assertEquals(4,f.pg.db.queryForObject("SELECT count(*) FROM billing_wallet_entry WHERE kind='sale'",Int::class.java))
        for (team in listOf(f.team,other)) {
            same(BigDecimal("9.99987712"),f.wallets.query.view(team).balance)
            same(BigDecimal.ZERO,f.wallets.query.view(team).reserved)
        }
    }

    @Test fun `forced release followed by duplicate late evidence takes only the actual sale`() = fixture(dataOnly = true) { f ->
        val req=f.input()
        val g=f.issued(f.leases(),req)
        val outcome=f.outcome(req,g)
        val finish=f.account.finish(req.requestId(),"one","A",80,20,12).put("startedAt",req.acceptedAt().toString())
        f.pg.db.update("UPDATE billing_prepaid_lease SET recover_at=now()-interval '1 minute' WHERE ledger_week=? AND id=?",
            prepaidLeaseWeek(g.leaseId()),g.leaseId())
        together({ f.returns.expire() },{ f.returns.expire() })
        same(BigDecimal.ZERO,f.wallets.query.view(f.team).reserved)
        assertTrue(f.account.events.accept(finish))
        together({ f.account.events.accept(outcome) },{ f.account.events.accept(outcome) })
        assertTrue(f.account.events.accept(finish))
        val amounts=f.pg.db.queryForList("SELECT amount FROM billing_wallet_entry WHERE kind='sale' AND request_id=?",BigDecimal::class.java,req.requestId())
        assertEquals(1,amounts.size)
        val debit = requireNotNull(amounts.single())
        same(BigDecimal("0.00006144"),debit.negate())
        same(BigDecimal.TEN + debit,f.wallets.query.view(f.team).balance)
        same(BigDecimal.ZERO,f.wallets.query.view(f.team).reserved)
    }

    @Test fun `late unpaid usage remains reviewable and a later top-up settles it once`() = fixture(dataOnly = true) { f ->
        val input=f.input()
        val g=f.issued(f.leases(),input)
        val outcome=f.outcome(input,g)
        f.pg.db.update("UPDATE billing_prepaid_lease SET recover_at=now()-interval '1 second' WHERE ledger_week=? AND id=?",
            prepaidLeaseWeek(g.leaseId()),g.leaseId())
        f.returns.expire()
        f.wallets.funding.fund(f.team,UUID.randomUUID(),WalletFunding("CNY",BigDecimal.TEN.negate(),"simulate later spend"),f.pg.financeActor)
        f.account.events.accept(outcome)
        val finish=f.account.finish(input.requestId(),"one","B",80,20,12)
        repeat(2) { f.account.events.accept(finish) }
        val reason=f.pg.db.queryForObject("SELECT hold_reason FROM billing_request WHERE request_id=?",String::class.java,input.requestId())
        assertEquals("wallet_lease_late_insufficient",reason)
        same(BigDecimal.ZERO,f.wallets.query.view(f.team).balance)
        f.wallets.funding.fund(f.team,UUID.randomUUID(),WalletFunding("CNY",BigDecimal.ONE,"top-up"),f.pg.financeActor)
        repeat(2) { f.account.ledger.recheck(input.requestId()) }
        same(BigDecimal("0.99993856"), f.wallets.query.view(f.team).balance)
        assertEquals(1,f.pg.db.queryForObject("SELECT count(*) FROM billing_wallet_entry WHERE reference=? AND kind='sale'",
            Int::class.java,input.requestId()))
    }
}
