package org.zooway.gateway.routing

import org.zooway.common.concurrency.SharedControlCall
import org.zooway.common.config.HttpClientPools
import org.zooway.common.id.UuidV7
import org.zooway.common.routing.ChannelRouting
import org.zooway.common.routing.ChannelRouting.*
import org.zooway.gateway.config.GatewayAccountSettings
import org.zooway.gateway.control.controlRequestTrace
import org.zooway.gateway.http.GatewayAdmissionFailure
import java.time.Duration
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import org.slf4j.LoggerFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.client.WebClient
import reactor.core.publisher.Mono

internal data class ChannelPermit(val target: ChannelRouting.Target, val states: Map<String, State>, val probe: UUID? = null,
                                  val deadline: Long = Long.MAX_VALUE)

@Component
internal class RouteControl(pools: HttpClientPools, accountsConfig: GatewayAccountSettings) {
    private val token = accountsConfig.serviceToken

    val http: WebClient = pools.controlClient().baseUrl(accountsConfig.controlUrl.toString() + "/internal/routing")
        .filter(controlRequestTrace).defaultHeaders { it.setBearerAuth(token) }
        .codecs { it.defaultCodecs().maxInMemorySize(8 * 1024 * 1024) }.build()
}

@Component
internal class ChannelAdmission(private val control: RouteControl) {
    private val log = LoggerFactory.getLogger(javaClass)
    private data class Snapshot(val view: View, val issued: Long) {
        val expires = issued + Duration.ofMillis(view.graceMs()).toNanos()
    }
    private data class Key(val scope: String, val epoch: Long, val cause: Cause, val probe: UUID?)
    @Volatile private var snapshot: Snapshot? = null
    private val refresh = SharedControlCall()
    private val pending = ConcurrentHashMap<Key, List<Fault>>()
    @Volatile private var retryFaultsAt = System.nanoTime()
    private val claiming = ConcurrentHashMap.newKeySet<String>()
    private val waiting = ConcurrentHashMap<String, Long>()

    /** Idle Pods read a view every five seconds. A pending fault can reach Control sooner. */
    @Scheduled(fixedDelay = 400)
    fun flushFaults(): Mono<Void> = Mono.defer {
        if (pending.isEmpty() || System.nanoTime() < retryFaultsAt) Mono.empty() else synchronize()
    }

    @Scheduled(fixedDelayString = "\${gateway.routing.refresh-interval:5s}")
    fun synchronize(): Mono<Void> = refresh.run {
        val batch = pending.entries.take(12).associate { it.key to it.value }
        val send = if (batch.isEmpty()) Mono.empty<Void>() else control.http.post().uri("/faults")
            .bodyValue(batch.values.flatten()).retrieve().toBodilessEntity().then()
        send.then(Mono.defer {
            val issued = System.nanoTime()
            control.http.get().uri("/view").retrieve().bodyToMono(View::class.java).doOnNext { view ->
                snapshot = Snapshot(view, issued)
                retryFaultsAt = issued
                val now = System.currentTimeMillis()
                waiting.entries.removeIf { it.value <= now }
                batch.forEach { (k, v) -> pending.remove(k, v) }
            }.then()
        }).timeout(Duration.ofSeconds(2)).doOnError {
            retryFaultsAt = System.nanoTime() + Duration.ofSeconds(5).toNanos()
            log.warn("route_control_sync_failed cause={}", it.javaClass.simpleName)
        }
    }

    // A valid view can predate the newly approved connection or its credential rotation.
    // Only refresh metadata here. The model request must still obtain its own normal channel permit.
    internal fun synchronizeTrialTarget(endpoint: String, expected: ChannelRouting.Target): Mono<Boolean> = Mono.defer {
        fun matches() = snapshot?.takeIf { it.expires > System.nanoTime() }?.view?.targets()?.get(endpoint) == expected
        if (matches()) return@defer Mono.just(true)
        val start = System.nanoTime()
        synchronize().then(Mono.defer {
            // An in-flight scheduled read may have started before the authorization snapshot.
            if (snapshot?.let { it.issued < start } == true && !matches())
                synchronize().then(Mono.fromSupplier { matches() })
            else Mono.just(matches())
        })
    }

    internal fun metrics(now: Long): Map<String,Long> {
        val current = snapshot
        val counts = mutableMapOf("channel_healthy" to 0L, "channel_cooling" to 0L, "channel_half_open" to 0L, "channel_probing" to 0L)
        val fresh = current != null && current.expires > System.nanoTime()
        if (current != null && fresh) for (target in current.view.targets().values) {
            val scopes = target.scopes()
            val states = scopes.mapNotNull(current.view.states()::get)
            val state = when {
                states.any { it.leaseUntilMs() > now } -> "channel_probing"
                scopes.any { unavailable(current.view, it, now) } -> "channel_cooling"
                states.any { it.untilMs() > 0 } -> "channel_half_open"
                else -> "channel_healthy"
            }
            counts[state] = counts.getValue(state) + 1
        }
        counts["channel_snapshot_available"] = if (fresh) 1 else 0
        return counts
    }

    fun cooling(endpoint: String): Boolean {
        val current = snapshot?.takeIf { it.expires > System.nanoTime() } ?: return false
        val target = current.view.targets()[endpoint] ?: return false
        return target.scopes().any { unavailable(current.view, it, System.currentTimeMillis()) }
    }

    private fun unavailable(view: View, scope: String, now: Long): Boolean {
        val state = view.states()[scope]
        return (state != null && maxOf(state.untilMs(), state.leaseUntilMs()) > now) ||
            locallyCooling(scope, state?.epoch() ?: 0L, view, now)
    }

    fun admit(endpoint: String, deadline: Long): Mono<ChannelPermit> = Mono.defer {
        val current = snapshot
        if (current != null && current.expires > System.nanoTime()) return@defer admit(current.view, endpoint, deadline)
        synchronize().onErrorResume { Mono.empty() }.then(Mono.defer {
            val fresh = snapshot?.takeIf { it.expires > System.nanoTime() }
            if (fresh == null) Mono.error(GatewayAdmissionFailure("channel_health", "snapshot_unavailable",
                "Channel health snapshot unavailable", status = HttpStatus.SERVICE_UNAVAILABLE))
            else admit(fresh.view, endpoint, deadline)
        })
    }

    private fun admit(view: View, endpoint: String, deadline: Long): Mono<ChannelPermit> {
        val target = view.targets()[endpoint] ?: return Mono.empty()
        val states = target.scopes().mapNotNull { scope -> view.states()[scope]?.let { scope to it } }.toMap()
        val permit = ChannelPermit(target, states)
        val now = System.currentTimeMillis()
        if (target.scopes().any { unavailable(view, it, now) }) return Mono.empty()
        val open = states.filterValues { it.untilMs() > 0 }.keys
        if (open.isEmpty()) return Mono.just(permit)
        val gate = open.sorted().first()
        if (now >= deadline || (waiting[gate] ?: 0L) > now || !claiming.add(gate)) return Mono.empty()
        val token = UuidV7.create()
        return control.http.post().uri("/claim").bodyValue(Claim(endpoint, token, minOf(305_000, deadline-now)))
            .retrieve().bodyToMono(Lease::class.java).timeout(Duration.ofSeconds(2)).flatMap { lease ->
                // Both the new claimant and the previous owner can see a late HTTP reply. The
                // token fences closure; the delegated deadline ends the call before the lease expires.
                if (!lease.granted()) {
                    waiting[gate] = minOf(now + 500, lease.untilMs())
                    Mono.empty()
                } else {
                    val bound = minOf(deadline, lease.untilMs() - 250)
                    if (bound <= System.currentTimeMillis()) Mono.empty() else Mono.just(permit.copy(probe = token, deadline = bound))
                }
            }.doOnError { log.warn("channel_probe_claim_failed endpoint={}", endpoint) }
            .onErrorResume { Mono.empty() }.doFinally { claiming.remove(gate) }
    }

    private fun locallyCooling(scope: String, epoch: Long, view: View, now: Long): Boolean {
        for (cause in immediateCauses) if (pending.containsKey(Key(scope,epoch,cause,null))) return true
        val errors = pending[Key(scope,epoch,Cause.SERVER,null)] ?: return false
        return errors.count { it.atMs() >= now - view.serverWindowMs() } >= view.serverThreshold()
    }

    fun observe(permit: ChannelPermit, headers: HttpHeaders): Mono<Void> {
        val label = headers.getFirst(ChannelRouting.OUTCOME)
        if (label == null) {
            val token = permit.probe ?: return Mono.empty()
            if (headers.getFirst(org.zooway.common.delegation.ATTEMPT_RESULT_HEADER) != "complete") return Mono.empty()
            return control.http.post().uri("/complete/{token}", token).retrieve().toBodilessEntity().then()
                .timeout(Duration.ofMillis(750)).onErrorResume { Mono.empty() }
        }
        val cause = Cause.entries.firstOrNull { it.name == label } ?: return Mono.empty()
        if (cause != Cause.SERVER && cause !in immediateCauses) return Mono.empty()
        val scope = permit.target.scope(cause)
        val state = permit.states[scope]
        val owner = permit.probe.takeIf { state != null && state.untilMs() > 0L }
        val key = Key(scope, state?.epoch() ?: 0L, cause, owner)
        val now = System.currentTimeMillis()
        val retry = if (cause == Cause.RATE_LIMIT) retryAfter(headers.getFirst(HttpHeaders.RETRY_AFTER), now) else 0L
        val fault = Fault(scope, key.epoch, cause, UuidV7.create(), now, retry, owner)
        // Concurrent completions merge at most 16 distinct 5xx samples or the strongest Retry-After per scope.
        pending.compute(key) { _, previous ->
            when {
                previous.isNullOrEmpty() -> listOf(fault)
                cause == Cause.SERVER -> (previous.takeLast(15) + fault)
                retry > previous.first().retryAtMs() -> listOf(fault)
                else -> previous
            }
        }
        return Mono.empty()
    }
}

private val immediateCauses = listOf(Cause.CREDENTIAL,Cause.BILLING,Cause.PERMISSION,Cause.RATE_LIMIT)

internal fun retryAfter(header: String?, now: Long): Long {
    val value = header?.trim()?.takeIf { it.length in 1..80 } ?: return 0L
    val limit = now + Duration.ofDays(30).toMillis()
    val seconds = value.toLongOrNull()
    if (seconds != null) return if (seconds < 0) 0 else now + seconds.coerceAtMost(30L * 86400) * 1000
    return runCatching { ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }
        .getOrDefault(0L).coerceIn(0,limit)
}
