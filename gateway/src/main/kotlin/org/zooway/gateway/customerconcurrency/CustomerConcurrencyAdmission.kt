package org.zooway.gateway.customerconcurrency

import org.zooway.common.concurrency.CustomerConcurrency.*
import org.zooway.common.concurrency.CustomerConcurrencyLimit
import org.zooway.common.id.UuidV7
import org.zooway.common.observability.AttemptRef
import org.zooway.gateway.config.CustomerConcurrencySettings
import org.zooway.gateway.http.GatewayAdmissionFailure
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.core.publisher.Sinks
import reactor.core.scheduler.Schedulers
import reactor.util.context.Context

@Component
class CustomerConcurrencyAdmission internal constructor(
    private val control: CustomerConcurrencyControl,
    customerShares: CustomerConcurrencySettings
) {
    private val podName = customerShares.podName

    private val log = LoggerFactory.getLogger(javaClass)
    private val podId = "${podName.take(80)}-${UuidV7.create()}"
    private val active = java.util.concurrent.atomic.LongAdder()

    internal fun metrics(now: Long): Map<String,Long> {
        val used = active.sum()
        val idle = hot.values.sumOf { batches -> batches.values.sumOf { it.idle(now) } }
        return mapOf("customer_slots" to used + idle, "customer_in_flight" to used)
    }

    private val hot = ConcurrentHashMap<UUID, ConcurrentHashMap<UUID, CustomerLease>>()
    private val sampledLeases = ConcurrentHashMap<UUID, CustomerLease>()
    private val reporting = AtomicBoolean()
    private data class Refill(val shared: Boolean, val blocked: UUID? = null)
    private val filling = ConcurrentHashMap<Need, Sinks.One<Refill>>()
    @Volatile private var revisions = emptyMap<UUID, Long>()

    internal fun installRules(rules: List<CustomerConcurrencyLimit>): Map<UUID, CustomerConcurrencyRules> {
        val next = rules.associate { it.ruleId() to it.revision() }
        revisions = next
        val retired = hot.values.flatMap { batches -> batches.values.filter { next[it.lease.ruleId()] != it.lease.revision() } }
        returnSlots(retired.mapNotNull(::retire)).subscribe()
        return rules.groupBy { it.teamId() }.mapValues { (_, rows) -> CustomerConcurrencyRules(rows) }
    }

    internal fun acquireRequest(access: CustomerConcurrencyAccess?, publicModel: String, deadline: Long): Mono<CustomerConcurrencyDecision> =
        acquire(access?.rules?.request(access.keyId, publicModel).orEmpty(), deadline)

    internal fun acquireEndpoint(access: CustomerConcurrencyAccess?, endpoint: String, deadline: Long): Mono<CustomerConcurrencyDecision> =
        acquire(access?.rules?.endpoint(endpoint).orEmpty(), deadline)

    private fun acquire(rules: List<CustomerConcurrencyLimit>, deadline: Long): Mono<CustomerConcurrencyDecision> = Mono.deferContextual { context ->
        val left = deadline - System.currentTimeMillis()
        if (left <= 0) return@deferContextual Mono.error(expired())
        if (rules.isEmpty()) return@deferContextual Mono.just(CustomerConcurrencyDecision.Unlimited)
        if (rules.any { revisions[it.ruleId()] != it.revision() }) return@deferContextual Mono.error(unavailable())
        val disabled = rules.firstOrNull { it.limit() == 0 }
        if (disabled != null) return@deferContextual Mono.just(CustomerConcurrencyDecision.Full(disabled.scope()))

        val ref = context.getOrDefault<AttemptRef>(AttemptRef::class.java, null)
        val captured = if (ref == null) Context.empty() else Context.of(AttemptRef::class.java, ref)
        // An acquire may already have committed when its HTTP caller disappears. Keep that one operation alive
        // and return the confirmed leases if its waiter left before they could be handed over.
        val waiting = AtomicBoolean(true)
        val attempt = Reservation(rules, deadline, captured, waiting)
        attempt.take().doOnNext { decision ->
            if (!waiting.compareAndSet(true, false) && decision is CustomerConcurrencyDecision.Granted) decision.permit.release().subscribe()
        }.contextWrite(captured).cache().doOnCancel { waiting.set(false) }
            .timeout(Duration.ofMillis(left), Mono.error { expired() })
    }.doOnDiscard(CustomerConcurrencyDecision.Granted::class.java) { it.permit.release().subscribe() }

    private inner class Reservation(val rules: List<CustomerConcurrencyLimit>, val deadline: Long, val context: Context, val waiting: AtomicBoolean) {
        fun take(bypass: Set<UUID> = emptySet(), blocked: UUID? = null): Mono<CustomerConcurrencyDecision> {
            if (!waiting.get() || deadline <= System.currentTimeMillis()) return Mono.error(expired())
            if (rules.any { revisions[it.ruleId()] != it.revision() }) return Mono.error(unavailable())
            val held = ArrayList<CustomerLease>(rules.size)
            val missing = rules.filter { rule ->
                val local = hot[rule.ruleId()]?.values?.firstOrNull { it.lease.revision() == rule.revision() && it.reserve(deadline) }
                if (local != null) {
                    held.add(local)
                    active.increment()
                }
                local == null
            }
            if (missing.isEmpty()) return Mono.just(granted(held, deadline, context))
            val exhausted = missing.firstOrNull { it.ruleId() == blocked }
            if (exhausted != null) return finish(held).thenReturn(CustomerConcurrencyDecision.Full(exhausted.scope()))
            val target = missing.firstOrNull { it.preallocatePercent() > 0 && it.ruleId() !in bypass }
                ?: return reserve(missing, held, deadline, context)
            return refill(Need(target.ruleId(), target.revision()), missing, held, bypass)
        }

        private fun refill(key: Need, missing: List<CustomerConcurrencyLimit>, held: MutableList<CustomerLease>, bypass: Set<UUID>): Mono<CustomerConcurrencyDecision> {
            val done = Sinks.one<Refill>()
            val current = filling.putIfAbsent(key, done)
            if (current != null) return finish(held).then(current.asMono()).flatMap { result ->
                // A mobile, one-use grant belongs to its original caller. The next caller can make its own claim.
                take(if (result.shared) bypass else bypass + key.ruleId(), result.blocked)
            }
            var blocked: UUID? = null
            return reserve(missing, held, deadline, context) { blocked = it }.doOnSuccess {
                val batch = held.any { slot -> slot.lease.ruleId() == key.ruleId() && slot.lease.reusable() && slot.lease.slots() > 1 }
                filling.remove(key, done)
                done.tryEmitValue(Refill(batch, blocked))
            }.doOnError { failure ->
                filling.remove(key, done)
                if (deadline <= System.currentTimeMillis()) done.tryEmitValue(Refill(false)) else done.tryEmitError(failure)
            }
        }
    }

    private fun reserve(missing: List<CustomerConcurrencyLimit>, held: MutableList<CustomerLease>, deadline: Long, context: Context,
                        onFull: (UUID) -> Unit = {}): Mono<CustomerConcurrencyDecision> {
        val request = Acquire(podId, UuidV7.create(), deadline, missing.map { Need(it.ruleId(), it.revision()) })
        return control.acquire(request).flatMap { reply ->
            when (reply.status()) {
                "granted" -> accept(request, reply.leases(), held, context)
                "exhausted" -> {
                    if (reply.leases().isNotEmpty()) return@flatMap Mono.error(unavailable())
                    val exhausted = missing.firstOrNull { it.ruleId() == reply.blockedRuleId() }
                        ?: return@flatMap Mono.error(unavailable())
                    onFull(exhausted.ruleId())
                    finish(held).thenReturn(CustomerConcurrencyDecision.Full(exhausted.scope()))
                }
                else -> Mono.error(unavailable())
            }
        }.onErrorResume { failure ->
            log.debug("Customer concurrency unavailable operationId={} cause={}", request.operationId(), failure.javaClass.simpleName)
            val error = when {
                System.currentTimeMillis() >= deadline -> expired()
                failure is GatewayAdmissionFailure -> failure
                else -> GatewayAdmissionFailure.control("customer_concurrency", "Customer concurrency configuration unavailable", failure)
            }
            finish(held).then(Mono.error(error))
        }
    }

    private fun accept(request: Acquire, leases: List<Lease>, held: MutableList<CustomerLease>, context: Context): Mono<CustomerConcurrencyDecision> {
        val expected = request.rules().associate { it.ruleId() to it.revision() }
        val observed = leases.associate { it.ruleId() to it.revision() }
        val valid = observed == expected && leases.size == expected.size && leases.map { it.leaseId() }.distinct().size == leases.size &&
            leases.all { it.slots() >= 1 && (it.reusable() || it.slots() == 1) && it.expiresAtMs() >= request.deadlineMs() }
        if (!valid) return Mono.error(unavailable())
        if (request.deadlineMs() <= System.currentTimeMillis()) {
            return returnSlots(leases.map { Return(it.leaseId(), 0) }).then(Mono.error(unavailable()))
        }
        for (lease in leases) {
            val local = CustomerLease(lease)
            held.add(local)
            active.increment()
            if (lease.reusable()) remember(local)
        }
        return Mono.just(granted(held, request.deadlineMs(), context))
    }

    private fun granted(held: List<CustomerLease>, deadline: Long, context: Context): CustomerConcurrencyDecision.Granted =
        CustomerConcurrencyDecision.Granted(CustomerConcurrencyPermit(deadline, context) { finish(held) })

    private fun remember(local: CustomerLease) {
        val lease = local.lease
        sampledLeases[lease.leaseId()] = local
        hot.compute(lease.ruleId()) { _, existing ->
            val batches = existing ?: ConcurrentHashMap()
            batches[lease.leaseId()] = local
            batches
        }
        val remaining = lease.availableUntilMs() - System.currentTimeMillis()
        if (remaining <= 0 || revisions[lease.ruleId()] != lease.revision()) retireAndReport(local)
        else Schedulers.parallel().schedule({ retireAndReport(local) }, remaining, TimeUnit.MILLISECONDS)
    }

    private fun retireAndReport(local: CustomerLease) {
        retire(local)?.let { returnSlots(listOf(it)).subscribe() }
    }

    // Keep observing retired hot grants while they still have callers. Ordinary and durable one-use
    // grants already have their actual occupancy recorded at admission and release in Control.
    @Scheduled(fixedDelayString = "\${ZOOWAY_NODE_SAMPLE_INTERVAL:15s}")
    fun reportUsage() {
        if (sampledLeases.isEmpty() || !reporting.compareAndSet(false, true)) return
        sampleUsage().doFinally { reporting.set(false) }.subscribe({}, { failure ->
            log.warn("Customer concurrency usage sample unavailable cause={}", failure.javaClass.simpleName)
        })
    }

    internal fun sampleUsage(): Mono<Void> = Mono.defer {
        val at = System.currentTimeMillis()
        Flux.fromIterable(sampledLeases.entries).map { (id, local) ->
            local.sample(at) ?: run {
                sampledLeases.remove(id, local)
                LeaseUse(id, 0)
            }
        }.buffer(256).concatMap { control.report(UsageSample(podId, at, it)) }.then()
    }

    private fun retire(local: CustomerLease): Return? {
        val lease = local.lease
        hot.computeIfPresent(lease.ruleId()) { _, batches ->
            batches.remove(lease.leaseId(), local)
            batches.takeUnless { it.isEmpty() }
        }
        return local.retire()
    }

    private fun finish(held: List<CustomerLease>): Mono<Void> {
        active.add(-held.size.toLong())
        return returnSlots(held.mapNotNull { it.finish() })
    }

    private fun returnSlots(items: List<Return>): Mono<Void> {
        if (items.isEmpty()) return Mono.empty()
        return control.release(Release(podId, items)).onErrorResume {
            // Until its DB expiry, an unconfirmed return stays owned by this JVM. It cannot be spent twice.
            log.warn("Customer concurrency return unconfirmed count={} cause={}", items.size, it.javaClass.simpleName)
            Mono.empty()
        }
    }

    private fun expired() = ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "Request deadline expired")
    private fun unavailable() = GatewayAdmissionFailure("customer_concurrency", "configuration_unavailable", "Customer concurrency configuration unavailable")
}
