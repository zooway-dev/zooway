package org.zooway.gateway.access

import org.zooway.common.access.AccessSnapshot
import org.zooway.common.observability.AttemptRef
import org.zooway.gateway.config.GatewayAccountSettings
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicReference
import org.slf4j.LoggerFactory
import org.springframework.util.ConcurrentLruCache
import org.springframework.web.reactive.function.client.WebClient
import reactor.core.publisher.Mono
import reactor.core.publisher.Sinks
import reactor.core.scheduler.Schedulers

internal class GatewayAffinity(private val http: WebClient, settings: GatewayAccountSettings) {
    data class Key(val key: UUID, val model: String, val api: String, val revision: Long, val business: String)
    private data class Entry(val value: Mono<AccessSnapshot.Preference>, val until: Long)
    private data class Confirmation(val key: Key, val preference: AccessSnapshot.Preference, val attempt: AttemptRef?)
    private val ttl = settings.affinityCacheTtl.toNanos().also { require(it > 0) }
    private val timeout = settings.timeout
    private val cache = ConcurrentLruCache<Key, AtomicReference<Entry?>>(4096) { AtomicReference() }
    private val pending = Sinks.many().unicast().onBackpressureBuffer(ArrayBlockingQueue<Confirmation>(256))
    private val log = LoggerFactory.getLogger(javaClass)
    private val path = "/internal/accounts/keys/{key}/affinity?model={model}&api={api}&revision={revision}&businessId={businessId}"
    private val drained = Sinks.empty<Void>()
    private val worker = pending.asFlux().publishOn(Schedulers.parallel(), 1).flatMap(::persist, 4)
        .doFinally { drained.tryEmitEmpty() }.subscribe()

    fun preference(key: Key): Mono<AccessSnapshot.Preference> {
        val now = System.nanoTime()
        val entry = cache.get(key).updateAndGet { previous ->
            if (previous != null && now < previous.until) previous else Entry(load(key).cache(), now + ttl)
        }
        return requireNotNull(entry).value
    }

    private fun load(k: Key) = http.get().uri(path, k.key, k.model, k.api, k.revision, k.business)
        .retrieve().bodyToMono(AccessSnapshot.Preference::class.java).timeout(timeout)
        .onErrorResume { error ->
            log.warn("Affinity lookup unavailable keyId={} api={} cause={}", k.key, k.api, error.javaClass.simpleName)
            Mono.empty()
        }.defaultIfEmpty(AccessSnapshot.Preference(null))

    fun remember(key: Key, endpoint: String, attempt: AttemptRef?) {
        val preference = AccessSnapshot.Preference(endpoint, Instant.now())
        cache.get(key).set(Entry(Mono.just(preference), System.nanoTime() + ttl))
        // Several Netty loops can confirm at once. Serialize just the non-blocking sink offers; publishOn
        // keeps subscription to Control and the HTTP response off this callback and outside the monitor.
        val offered = synchronized(pending) { pending.tryEmitNext(Confirmation(key, preference, attempt)) }
        if (offered.isFailure) log.warn("Affinity confirmation queue unavailable keyId={} reason={}", key.key, offered)
    }

    private fun persist(write: Confirmation): Mono<Void> {
        val k = write.key
        return http.put().uri(path, k.key, k.model, k.api, k.revision, k.business)
            .bodyValue(write.preference).retrieve().toBodilessEntity().timeout(timeout).then()
            .contextWrite { ctx -> write.attempt?.let { ctx.put(AttemptRef::class.java, it) } ?: ctx }
            .onErrorResume { error ->
                log.warn("Affinity confirmation unavailable keyId={} api={} cause={}", k.key, k.api, error.javaClass.simpleName)
                Mono.empty()
            }
    }

    fun close() {
        synchronized(pending) { pending.tryEmitComplete() }
        try { drained.asMono().block(timeout.plus(Duration.ofMillis(250))) } catch (_: IllegalStateException) {
            log.warn("Affinity confirmation queue did not drain before shutdown")
        } finally { worker.dispose() }
    }
}
