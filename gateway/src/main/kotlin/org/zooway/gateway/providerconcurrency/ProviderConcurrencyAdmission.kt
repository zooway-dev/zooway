package org.zooway.gateway.providerconcurrency

import org.zooway.common.concurrency.ProviderConcurrency
import org.zooway.common.concurrency.SharedControlCall
import org.zooway.common.id.UuidV7
import org.zooway.gateway.config.ProviderConcurrencySettings
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import reactor.core.Disposables
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers

sealed interface ProviderConcurrencyDecision {
    data object Unlimited : ProviderConcurrencyDecision
    data object Full : ProviderConcurrencyDecision
    data object NoSnapshot : ProviderConcurrencyDecision
    data class Granted(val permit: ProviderConcurrencyPermit) : ProviderConcurrencyDecision
}

class ProviderConcurrencyPermit internal constructor(deadline: Long, private val returnSlot: () -> Unit) {
    private val released = AtomicBoolean()
    private val expiry = Disposables.swap()

    init {
        try {
            expiry.update(Schedulers.parallel().schedule(::release, (deadline - System.currentTimeMillis()).coerceAtLeast(0), TimeUnit.MILLISECONDS))
        } catch (failure: RuntimeException) {
            release()
            throw failure
        }
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        expiry.dispose()
        returnSlot()
    }
}

@Component
class ProviderConcurrencyAdmission internal constructor(
    private val control: ProviderConcurrencyControl,
    shares: ProviderConcurrencySettings
) {
    private val podName = shares.podName

    private val log = LoggerFactory.getLogger(javaClass)
    private val podId = "${podName.take(80)}-${UuidV7.create()}"
    private val backoffMs = shares.busyBackoff.toMillis()
    private val resources = ConcurrentHashMap<String, LocalProviderConcurrency>()
    private val refreshing = SharedControlCall()
    @Volatile private var snapshot: ProviderConcurrency.Snapshot? = null
    @Volatile private var refreshAfter = 0L

    init { require(backoffMs > 0) { "Provider concurrency busy backoff must be positive" } }

    internal val snapshotReady: Boolean get() = freshSnapshot() != null

    internal fun metrics(now: Long): Map<String,Long> {
        val published = freshSnapshot()?.resources().orEmpty()
        var base = 0L
        var burst = 0L
        var active = 0L
        resources.forEach { (key, bucket) ->
            active += bucket.inFlight()
            if (key in published) {
                val (fixed, borrowed) = bucket.shares(now)
                base += fixed
                burst += borrowed
            }
        }
        return mapOf("provider_base_slots" to base, "provider_burst_slots" to burst, "provider_in_flight" to active)
    }

    internal fun knownFull(endpoint: String): Boolean {
        val view = freshSnapshot() ?: return false
        val bucket = view.endpoints()[endpoint]?.let(resources::get) ?: return false
        val now = System.currentTimeMillis()
        return !bucket.hasRoom(now) && !bucket.canBorrow(now, view.version())
    }

    internal fun occupancy(endpoint: String): Double? {
        val key = freshSnapshot()?.endpoints()?.get(endpoint) ?: return null
        return resources[key]?.occupancy(System.currentTimeMillis())
    }

    fun acquire(endpoint: String, deadline: Long): Mono<ProviderConcurrencyDecision> = Mono.defer {
        if (expired(deadline)) return@defer timeout()
        if (freshSnapshot() != null) return@defer admit(endpoint, deadline, 2)
        withinDeadline(refresh(), deadline).then(Mono.defer { admit(endpoint, deadline, 2) })
    }.doOnDiscard(ProviderConcurrencyDecision.Granted::class.java) { it.permit.release() }

    // A pod kept out of traffic cannot rely on acquire() to retry a failed first heartbeat.
    @Scheduled(initialDelay = 1, fixedRate = 1, timeUnit = TimeUnit.SECONDS)
    fun recoverSnapshot(): Mono<Void> = Mono.defer { if (snapshotReady) Mono.empty() else refresh() }

    @Scheduled(fixedRateString = "\${gateway.provider-concurrency.refresh-interval}")
    fun refresh(): Mono<Void> = refreshing.run {
        val now = System.currentTimeMillis()
        if (now < refreshAfter) return@run Mono.empty()
        val returns = resources.flatMap { (key, bucket) -> bucket.prepareReturns(key, now) }
        val active = resources.mapValues { it.value.inFlight() }.filterValues { it > 0 }
        control.refresh(ProviderConcurrency.Refresh(podId, returns, active)).doOnNext(::install)
            .doOnError { log.warn("Provider concurrency refresh unavailable ({})", it.javaClass.simpleName) }
            .onErrorResume {
                refreshAfter = System.currentTimeMillis() + backoffMs
                Mono.empty()
            }.then()
    }

    private fun install(next: ProviderConcurrency.Snapshot) {
        val previous = snapshot
        if (previous != null && (next.round() < previous.round() || next.version() < previous.version())) return
        require(next.round() >= 0 && next.version() >= 0 && next.validUntilMs() > System.currentTimeMillis())
        require(next.resources().keys.none { it.isNullOrBlank() } && next.endpoints().values.all { it in next.resources() })
        next.resources().values.forEach(::validateShare)
        next.resources().forEach { (key, share) -> resources.computeIfAbsent(key) { LocalProviderConcurrency() }.apply(next.version(), share) }
        snapshot = next
    }

    private fun freshSnapshot(): ProviderConcurrency.Snapshot? = snapshot?.takeIf { it.validUntilMs() > System.currentTimeMillis() }

    private fun admit(endpoint: String, deadline: Long, grantsLeft: Int): Mono<ProviderConcurrencyDecision> {
        val now = System.currentTimeMillis()
        if (now >= deadline) return timeout()
        val view = freshSnapshot() ?: return Mono.just(ProviderConcurrencyDecision.NoSnapshot)
        val key = view.endpoints()[endpoint] ?: return Mono.just(ProviderConcurrencyDecision.Unlimited)
        val bucket = resources.getValue(key)
        if (bucket.reserve(now)) return Mono.just(ProviderConcurrencyDecision.Granted(ProviderConcurrencyPermit(deadline, bucket::release)))
        if (grantsLeft == 0 || !bucket.canBorrow(now, view.version())) return Mono.just(ProviderConcurrencyDecision.Full)
        val borrow = bucket.borrowing.run { borrow(bucket, key, view, deadline) }
        return withinDeadline(borrow, deadline).then(Mono.defer {
            val next = freshSnapshot()
            val changed = next != null && (next.round() != view.round() || next.endpoints()[endpoint] != key)
            admit(endpoint, deadline, if (changed) grantsLeft - 1 else 0)
        })
    }

    private fun borrow(bucket: LocalProviderConcurrency, key: String, view: ProviderConcurrency.Snapshot, deadline: Long): Mono<Void> {
        val now = System.currentTimeMillis()
        if (now >= deadline || !bucket.canBorrow(now, view.version()) || bucket.hasRoom(now)) return Mono.empty()
        val round = view.round()
        val request = bucket.pendingGrant ?: ProviderConcurrency.Grant(podId, key, round, UuidV7.create().toString())
        bucket.pendingGrant = request
        return control.grant(request).flatMap { reply ->
            when (reply.status()) {
                "stale" -> {
                    bucket.pendingGrant = null
                    // Control has resolved the old request. A fresh ID can use our already-current round once.
                    if (request.round() < round && reply.round() == round) borrow(bucket, key, view, deadline)
                    else refresh().doOnSuccess {
                        if (freshSnapshot()?.round() == round) bucket.retryAfter = System.currentTimeMillis() + backoffMs
                    }
                }
                "granted", "exhausted" -> {
                    require(reply.round() >= round)
                    validateShare(reply.share())
                    bucket.apply(reply.version(), reply.share())
                    bucket.pendingGrant = null
                    if (reply.status() == "exhausted") bucket.exhaustedVersion = reply.version()
                    Mono.empty()
                }
                else -> Mono.error(IllegalStateException("Unknown provider concurrency grant status"))
            }
        }.onErrorResume {
            // A missing reply can hide a committed grant. Keep the original request until Control resolves it.
            bucket.retryAfter = System.currentTimeMillis() + backoffMs
            log.debug("Provider concurrency grant unavailable for providerConcurrencyKey={} ({})", key, it.javaClass.simpleName)
            Mono.empty()
        }
    }

    private fun validateShare(share: ProviderConcurrency.Share) {
        require(share.base() >= 0 && share.target() >= share.base())
        val seen = HashSet<String>()
        require(share.leases().all { it.remaining() >= 0 && it.expiresAtMs() > it.grantedAtMs() && seen.add(it.requestId()) })
    }

    private fun withinDeadline(work: Mono<Void>, deadline: Long): Mono<Void> {
        val left = deadline - System.currentTimeMillis()
        return if (left <= 0) timeout() else work.timeout(Duration.ofMillis(left), timeout())
    }

    private fun expired(deadline: Long) = deadline <= System.currentTimeMillis()
    private fun <T : Any> timeout(): Mono<T> = Mono.error(ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "Request deadline expired"))
}
