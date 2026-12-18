package org.zooway.gateway.access

import org.zooway.common.config.HttpClientPools
import org.zooway.common.access.*
import org.zooway.gateway.config.GatewayAccountSettings
import org.zooway.gateway.control.controlRequestTrace
import org.zooway.gateway.http.GatewayAdmissionFailure
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.util.ConcurrentLruCache
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.WebClientResponseException
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebFilterChain
import reactor.core.publisher.Mono
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

@Component
internal class GatewayWebSessions(pools: HttpClientPools, settings: GatewayAccountSettings) {
    private val http = pools.controlClient().baseUrl(settings.controlUrl.toString()).filter(controlRequestTrace)
        .defaultHeaders { it.setBearerAuth(settings.serviceToken) }.build()
    private val timeout = settings.timeout
    private val ttl = settings.webSessionTtl.toNanos()
    private data class Cached(val session: WebSession, val until: Long)
    private val cache = ConcurrentLruCache<WebSessionLookup, AtomicReference<Cached?>>(4096) { AtomicReference() }

    private val portal = ConcurrentLruCache<WebSessionLookup, Mono<Cached>>(4096) { key ->
        Mono.defer {
            val deadline = System.nanoTime() + ttl
            lookup(key).timeout(timeout).map { Cached(it, deadline) }
        }.cache({ hit ->
            val untilExpiry = java.time.Duration.between(Instant.now(), hit.session.expiresAt)
            minOf(java.time.Duration.ofNanos(hit.until - System.nanoTime()), untilExpiry)
                .coerceAtLeast(java.time.Duration.ZERO)
        }, { java.time.Duration.ZERO }, { java.time.Duration.ZERO })
    }

    // ConcurrentLruCache may construct different cold publishers for simultaneous misses.
    // Publish one canonical lookup before subscribing. Completion and cancellation release its entry.
    private val portalFlights = ConcurrentHashMap<WebSessionLookup, Mono<Cached>>()

    init { require(ttl > 0) }

    fun authenticate(audience: WebAudience, path: String, exchange: ServerWebExchange, chain: WebFilterChain): Mono<Void> {
        val header = exchange.request.headers[HttpHeaders.AUTHORIZATION]?.singleOrNull()
        val token = header?.takeIf { it.startsWith("Bearer ", true) }?.substring(7)
        if (token == null || token.length != 47 || !token.startsWith(audience.prefix))
            return Mono.error(ResponseStatusException(HttpStatus.UNAUTHORIZED))
        val key = WebSessionLookup(audience, credentialHash(token))
        val method = exchange.request.method
        return current(key).flatMap { session ->
            if (audience == WebAudience.ADMIN && !operatorAllows(session.permissions, "/admin$path", method.name())) {
                if (!operatorAllows(operatorPermissions, "/admin$path", method.name()))
                    return@flatMap Mono.error<Void>(ResponseStatusException(HttpStatus.NOT_FOUND))
                val denial = OperatorDenial(session.userId, session.login, method.name(), exchange.request.path.value(),
                    exchange.getAttribute<AuditOrigin>(AuditOrigin.HEADER)?.address.orEmpty())
                return@flatMap http.post().uri(WebSession.DENIAL).bodyValue(denial).retrieve().toBodilessEntity()
                    .timeout(timeout).onErrorMap { GatewayAdmissionFailure.control("operator_audit", "Audit service unavailable", it) }
                    .then(Mono.error<Void>(ResponseStatusException(HttpStatus.FORBIDDEN)))
            }
            exchange.attributes[WebSession::class.java.name] = session
            if (method == HttpMethod.DELETE && (path == "/account/session" || path == "/auth/session"))
                exchange.response.beforeCommit {
                    if (audience == WebAudience.PORTAL) {
                        portal.remove(key)
                        portalFlights.remove(key)
                    } else cache.remove(key)
                    Mono.empty()
                }
            chain.filter(exchange)
        }
    }

    private fun lookup(key: WebSessionLookup) =
        http.post().uri(WebSession.LOOKUP).bodyValue(key).retrieve().bodyToMono(WebSession::class.java)

    private fun current(key: WebSessionLookup): Mono<WebSession> = Mono.defer {
        if (key.audience == WebAudience.PORTAL) {
            val flight = portalFlights.computeIfAbsent(key, portal::get)
            return@defer flight.map(Cached::session).doFinally { portalFlights.remove(key, flight) }
        }
        val slot = cache.get(key)
        val cached = slot.get()
        val now = System.nanoTime()
        if (cached == null || now >= cached.until || !cached.session.expiresAt.isAfter(Instant.now())) {
            lookup(key).doOnNext { slot.set(Cached(it, now + ttl)) }
        } else {
            // Identity survives a cache hit. An operator's permissions or enabled status may already have changed.
            val actor = cached.session
            http.post().uri(WebSession.OPERATOR_GRANTS).bodyValue(OperatorGrantLookup(actor.userId, actor.operatorEpoch))
                .retrieve().bodyToMono(Array<String>::class.java).map { actor.copy(permissions = it.toSet()) }
        }
    }.switchIfEmpty(Mono.error { IllegalStateException("Missing Control session data") }).timeout(timeout)
        .onErrorMap { error ->
            if (error is WebClientResponseException && error.statusCode.value() == 401) {
                if (key.audience != WebAudience.PORTAL) cache.remove(key)
                ResponseStatusException(HttpStatus.UNAUTHORIZED)
            } else GatewayAdmissionFailure.control("web_session", "Session service unavailable", error)
        }
}
