package org.zooway.gateway.customerconcurrency

import org.zooway.common.concurrency.CustomerConcurrency.*
import org.zooway.common.concurrency.CustomerConcurrencyLimit
import org.zooway.common.observability.AttemptRef
import org.zooway.gateway.config.CustomerConcurrencySettings
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Mono
import reactor.core.publisher.Sinks

class CustomerConcurrencyAdmissionTest {
    private val team = UUID.randomUUID()
    private val key = UUID.randomUUID()

    private class Control : CustomerConcurrencyControl {
        val asks = CopyOnWriteArrayList<Acquire>()
        val returns = CopyOnWriteArrayList<Release>()
        val samples = CopyOnWriteArrayList<UsageSample>()
        val returnTraces = CopyOnWriteArrayList<AttemptRef?>()
        var answer: (Acquire) -> Mono<Reply> = { error("Unexpected acquire") }
        var ack: Mono<Void> = Mono.empty()

        override fun report(sample: UsageSample): Mono<Void> = Mono.fromRunnable { samples.add(sample) }

        override fun acquire(request: Acquire): Mono<Reply> {
            asks.add(request)
            return answer(request)
        }

        override fun release(request: Release): Mono<Void> = Mono.deferContextual { ctx ->
            returns.add(request)
            returnTraces.add(ctx.getOrDefault<AttemptRef>(AttemptRef::class.java, null))
            ack
        }
    }

    private fun rule(scope: String, target: String? = null, hot: Boolean = false, limit: Int = 10) =
        CustomerConcurrencyLimit(UUID.randomUUID(), 1, scope, team, target, limit, if (hot) 80 else 0, 5)

    private fun access(gateway: CustomerConcurrencyAdmission, vararg limits: CustomerConcurrencyLimit) =
        CustomerConcurrencyAccess(key, gateway.installRules(limits.toList())[team])

    private fun deadline() = System.currentTimeMillis() + 30_000

    private fun cold(request: Acquire, need: Need) = Lease(need.ruleId(), need.revision(), UUID.randomUUID(), 1, false,
        request.deadlineMs(), request.deadlineMs())

    private fun hot(need: Need, slots: Int, useUntil: Long = System.currentTimeMillis() + 60_000, expires: Long = useUntil + 305_000) =
        Lease(need.ruleId(), need.revision(), UUID.randomUUID(), slots, true, useUntil, expires)

    private fun permit(result: Mono<CustomerConcurrencyDecision>): CustomerConcurrencyPermit =
        (result.block() as CustomerConcurrencyDecision.Granted).permit

    @Test
    fun `sample tracks active callers in a hot grant including idle and retired transitions`() {
        val control = Control()
        val gateway = CustomerConcurrencyAdmission(control, CustomerConcurrencySettings("pod"))
        val limit = rule("team", hot = true)
        val member = access(gateway, limit)
        control.answer = { req -> Mono.just(Reply("granted", null, listOf(hot(req.rules().single(), 5)))) }
        fun sampled(): Int {
            gateway.sampleUsage().block()
            return control.samples.last().leases().single().inFlight()
        }
        val first = permit(gateway.acquireRequest(member,"m",deadline()))
        val second = permit(gateway.acquireRequest(member,"m",deadline()))
        assertEquals(2, sampled())
        first.release().block()
        second.release().block()
        assertEquals(0, sampled())
        val last = permit(gateway.acquireRequest(member,"m",deadline()))
        gateway.installRules(emptyList())
        assertEquals(1, sampled())
        last.release().block()
        assertEquals(0, sampled())
    }

    @Test
    fun `unconfigured teams and endpoints pass locally and distinct request dimensions use one Control decision`() {
        val control = Control()
        val gateway = CustomerConcurrencyAdmission(control, CustomerConcurrencySettings("pod-a"))
        assertSame(CustomerConcurrencyDecision.Unlimited, gateway.acquireRequest(access(gateway), "m", deadline()).block())
        assertSame(CustomerConcurrencyDecision.Unlimited, gateway.acquireRequest(null, "m", deadline()).block())
        assertTrue(control.asks.isEmpty())
        val tenant = rule("team")
        val apiKey = rule("api_key", key.toString())
        val model = rule("public_model", "m")
        val endpoint = rule("endpoint", "b")
        val access = access(gateway, tenant, apiKey, model, endpoint, rule("api_key", UUID.randomUUID().toString()))
        control.answer = { req -> Mono.just(Reply("granted", null, req.rules().map { cold(req, it) })) }
        val request = permit(gateway.acquireRequest(access, "m", deadline()))
        assertSame(CustomerConcurrencyDecision.Unlimited, gateway.acquireEndpoint(access, "a", deadline()).block())
        val attempt = permit(gateway.acquireEndpoint(access, "b", deadline()))
        assertEquals(listOf(tenant.ruleId(), apiKey.ruleId(), model.ruleId()), control.asks[0].rules().map { it.ruleId() })
        assertEquals(listOf(endpoint.ruleId()), control.asks[1].rules().map { it.ruleId() })
        attempt.release().block()
        request.release().block()
        assertEquals(listOf(1, 3), control.returns.map { it.leases().size })
    }

    @Test
    fun `mixed hot and cold request holds each scope once and a cold denial rolls back the local slot`() {
        val control = Control()
        val gateway = CustomerConcurrencyAdmission(control, CustomerConcurrencySettings("pod-a"))
        val tenant = rule("team", hot = true)
        val apiKey = rule("api_key", key.toString())
        val access = access(gateway, tenant, apiKey)
        control.answer = { req -> Mono.just(Reply("granted", null, req.rules().map {
            if (it.ruleId() == tenant.ruleId()) hot(it, 2) else cold(req, it)
        })) }
        val first = permit(gateway.acquireRequest(access, "m", deadline()))
        val second = permit(gateway.acquireRequest(access, "m", deadline()))
        assertEquals(listOf(apiKey.ruleId()), control.asks.last().rules().map { it.ruleId() })
        control.answer = { Mono.just(Reply("exhausted", apiKey.ruleId(), emptyList())) }
        assertEquals(CustomerConcurrencyDecision.Full("api_key"), gateway.acquireRequest(access, "m", deadline()).block())
        assertEquals(2, control.asks.last().rules().size)
        second.release().block()
        assertEquals(CustomerConcurrencyDecision.Full("api_key"), gateway.acquireRequest(access, "m", deadline()).block())
        control.answer = { req -> Mono.just(Reply("granted", null, req.rules().map { cold(req, it) })) }
        val third = permit(gateway.acquireRequest(access, "m", deadline()))
        assertEquals(listOf(apiKey.ruleId()), control.asks.last().rules().map { it.ruleId() })
        assertTrue(control.returns.all { release -> release.leases().all { it.remaining() == 0 } })
        first.release().block()
        third.release().block()
    }

    @Test
    fun `simultaneous first requests share the arriving hot batch without sharing one-use rights`() {
        val control = Control()
        val gateway = CustomerConcurrencyAdmission(control, CustomerConcurrencySettings("pod-a"))
        val tenant = rule("team", hot = true)
        val apiKey = rule("api_key", key.toString())
        val access = access(gateway, tenant, apiKey)
        val pending = Sinks.one<Reply>()
        control.answer = { pending.asMono() }
        val requests = (1..10).map { gateway.acquireRequest(access, "m", deadline()).toFuture() }
        val first = control.asks.single()
        val batch = hot(Need(tenant.ruleId(), 1), 10)
        control.answer = { req -> Mono.just(Reply("granted", null, req.rules().map { cold(req, it) })) }
        pending.tryEmitValue(Reply("granted", null, listOf(batch, cold(first, Need(apiKey.ruleId(), 1))))).orThrow()
        val permits = requests.map { (it.get(2, TimeUnit.SECONDS) as CustomerConcurrencyDecision.Granted).permit }
        assertEquals(10, control.asks.size)
        assertTrue(control.asks.drop(1).all { it.rules() == listOf(Need(apiKey.ruleId(), 1)) })
        permits.forEach { it.release().block() }
        val coldReturns = control.returns.map { it.leases().single().leaseId() }
        assertEquals(10, coldReturns.distinct().size)
        assertFalse(batch.leaseId() in coldReturns)
    }

    @Test
    fun `local limits and coalesced denials report their scope and an unknown blocked rule is unavailable`() {
        val control = Control()
        val gateway = CustomerConcurrencyAdmission(control, CustomerConcurrencySettings("pod-a"))
        val local = access(gateway, rule("endpoint", "a", limit = 0))
        assertEquals(CustomerConcurrencyDecision.Full("endpoint"), gateway.acquireEndpoint(local, "a", deadline()).block())
        assertTrue(control.asks.isEmpty())
        val team = rule("team", hot = true)
        val published = rule("public_model", "m")
        val access = access(gateway, team, published)
        val pending = Sinks.one<Reply>()
        control.answer = { pending.asMono() }
        val waiters = (1..3).map { gateway.acquireRequest(access, "m", deadline()).toFuture() }
        pending.tryEmitValue(Reply("exhausted", published.ruleId(), emptyList())).orThrow()
        waiters.forEach { assertEquals(CustomerConcurrencyDecision.Full("public_model"), it.get(2, TimeUnit.SECONDS)) }
        assertEquals(1, control.asks.size)
        for (unknown in listOf(null, UUID.randomUUID())) {
            control.answer = { Mono.just(Reply("exhausted", unknown, emptyList())) }
            val error = assertThrows(ResponseStatusException::class.java) { gateway.acquireRequest(access, "m", deadline()).block() }
            assertEquals(503, error.statusCode.value())
        }
    }

    @Test
    fun `retiring a rule gives back only idle rights until its real users have finished`() {
        val control = Control()
        val gateway = CustomerConcurrencyAdmission(control, CustomerConcurrencySettings("pod-a"))
        val tenant = rule("team", hot = true)
        val access = access(gateway, tenant)
        val batch = hot(Need(tenant.ruleId(), 1), 5)
        control.answer = { Mono.just(Reply("granted", null, listOf(batch))) }
        val first = permit(gateway.acquireRequest(access, "m", deadline()))
        val second = permit(gateway.acquireRequest(access, "m", deadline()))
        gateway.installRules(emptyList())
        assertEquals(listOf(Return(batch.leaseId(), 2)), control.returns.single().leases())
        val stale = assertThrows(ResponseStatusException::class.java) { gateway.acquireRequest(access, "m", deadline()).block() }
        assertEquals(503, stale.statusCode.value())
        second.release().block()
        second.release().block()
        first.release().block()
        assertEquals(listOf(2, 1, 0), control.returns.map { it.leases().single().remaining() })
        assertEquals(1, control.asks.size)
    }

    @Test
    fun `release and abandonment share an acknowledged cold return with the admission trace`() {
        val control = Control()
        val gateway = CustomerConcurrencyAdmission(control, CustomerConcurrencySettings("pod-a"))
        val access = access(gateway, rule("team"))
        val trace = AttemptRef("request-at-entrance", "attempt-at-entrance")
        control.answer = { req -> Mono.just(Reply("granted", null, req.rules().map { cold(req, it) })) }
        val first = permit(gateway.acquireRequest(access, "m", deadline()).contextWrite { it.put(AttemptRef::class.java, trace) })
        val confirmation = Sinks.empty<Void>()
        control.ack = confirmation.asMono()
        val acknowledged = first.release().toFuture()
        val duplicate = first.release().toFuture()
        assertFalse(acknowledged.isDone)
        confirmation.tryEmitEmpty().orThrow()
        acknowledged.get(2, TimeUnit.SECONDS)
        duplicate.get(2, TimeUnit.SECONDS)
        assertEquals(1, control.returns.size)
        val pending = Sinks.one<Reply>()
        control.answer = { pending.asMono() }
        val waiter = gateway.acquireRequest(access, "m", deadline()).contextWrite { it.put(AttemptRef::class.java, trace) }.subscribe()
        waiter.dispose()
        val req = control.asks.last()
        pending.tryEmitValue(Reply("granted", null, req.rules().map { cold(req, it) })).orThrow()
        assertEquals(listOf(trace, trace), control.returnTraces)
        assertEquals(2, control.returns.size)
    }

    @Test
    fun `unconfirmed execution frees its slot at the original deadline and later deadlines need additional rights`() {
        val control = Control()
        val gateway = CustomerConcurrencyAdmission(control, CustomerConcurrencySettings("pod-a"))
        val tenant = rule("team", hot = true)
        val access = access(gateway, tenant)
        val now = System.currentTimeMillis()
        val batch = hot(Need(tenant.ruleId(), 1), 1, now + 8_000, now + 10_000)
        control.answer = { Mono.just(Reply("granted", null, listOf(batch))) }
        val abandoned = permit(gateway.acquireRequest(access, "m", now + 350))
        control.answer = { Mono.just(Reply("exhausted", tenant.ruleId(), emptyList())) }
        assertEquals(CustomerConcurrencyDecision.Full("team"), gateway.acquireRequest(access, "m", now + 5_000).block())
        Mono.delay(Duration.ofMillis(400)).block()
        assertEquals(CustomerConcurrencyDecision.Full("team"), gateway.acquireRequest(access, "m", now + 30_000).block())
        val active = permit(gateway.acquireRequest(access, "m", now + 5_000))
        abandoned.release().block()
        assertEquals(CustomerConcurrencyDecision.Full("team"), gateway.acquireRequest(access, "m", now + 5_000).block())
        active.release().block()
        assertEquals(4, control.asks.size)
    }
}
