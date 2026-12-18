package org.zooway.gateway.billing

import org.zooway.common.billing.PrepaidLease
import org.zooway.common.billing.WalletReservation
import org.zooway.common.config.HttpClientPools
import org.zooway.common.observability.GatewayRequestId
import org.zooway.gateway.config.GatewayAccountSettings
import org.zooway.gateway.config.GatewayPrepaidLeaseSettings
import org.zooway.gateway.control.controlRequestTrace
import org.zooway.gateway.http.GatewayAdmissionFailure
import org.zooway.gateway.observability.GatewayAttempts
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import org.slf4j.LoggerFactory
import org.springframework.context.ApplicationContext
import org.springframework.context.event.ContextClosedEvent
import org.springframework.context.event.EventListener
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.client.WebClientResponseException
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.util.retry.Retry

private val busyBackoff = Duration.ofMillis(25)
private val errorQuiet = Duration.ofMillis(250)
private fun confirmedBusy(error: Throwable) = error is GatewayAdmissionFailure &&
    error.failureCode == WalletReservation.BUSY && (error.cause as? WebClientResponseException)?.statusCode?.value() == 503
private val retryBusy = Retry.backoff(3, busyBackoff).maxBackoff(Duration.ofMillis(100)).jitter(0.0)
    .filter(::confirmedBusy).onRetryExhaustedThrow { _, signal -> signal.failure() }

@Component
internal class PrepaidLeaseClient(
    pools: HttpClientPools, accounts: GatewayAccountSettings,
    private val settings: GatewayPrepaidLeaseSettings, private val context: ApplicationContext,
    private val slot: org.zooway.common.slots.SlotAdmission? = null,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val nextStrictWarning = AtomicLong(System.nanoTime())
    // A restart must still count the previous process's outstanding blocks against this Pod's cap.
    // Each returned balance belongs to a unique lease ID that this JVM actually received.
    private val holder get() = if (slot == null) settings.podId else requireNotNull(slot.writer).holder()
    private val http = pools.controlClient().baseUrl(accounts.controlUrl.toString()).filter(controlRequestTrace)
        .defaultHeaders { it.setBearerAuth(accounts.serviceToken) }.build()
    private val acquireTimeout = settings.acquireTimeout
    private data class Quote(val current: LocalPrepaidLease? = null, val standby: LocalPrepaidLease? = null,
                             val flight: PreparedAcquire? = null) {
        fun orNull() = takeUnless { current == null && standby == null && flight == null }
        fun hasReplacement(observed: LocalPrepaidLease?) =
            standby != null || (current != null && current !== observed && !current.sealed)
    }
    private val quotes = ConcurrentHashMap<PrepaidQuoteKey, Quote>()
    private val blocks = ConcurrentHashMap<UUID, LocalPrepaidLease>()
    private class PreparedAcquire(val id: UUID, val load: Mono<Boolean>) {
        // A lost reply may hide a committed grant. Retry the same grant ID beyond its 60-second spending lifetime.
        @Volatile var keepUntil = System.nanoTime() + Duration.ofMinutes(2).toNanos()
        @Volatile var recalled = false
    }
    @Volatile private var stopping = false
    private val strict = WalletReservation.Grant(false,null,null,null)

    /** Called from a subscribed wallet admission. Null needs a refill, a non-prepaid grant selects strict. */
    fun trySpend(request: WalletReservation.Request, attempts: GatewayAttempts): WalletReservation.Grant? {
        slot?.requireReady()
        return if (stopping) strict else take(PrepaidQuoteKey(request), request, attempts)
    }

    /** Empty asks the caller to use the existing one-request strict admission. */
    fun spend(request: WalletReservation.Request, attempts: GatewayAttempts): Mono<WalletReservation.Grant> {
        val key = PrepaidQuoteKey(request)
        return Mono.defer {
            slot?.requireReady()
            if (stopping) return@defer Mono.empty()
            val grant = take(key,request,attempts)
            if (grant != null) return@defer Mono.justOrEmpty(grant.takeIf { it.prepaid() })
            // Only a refill can lose its new block to another spender and need to try again.
            acquire(key,request,null).flatMap { leased ->
                if (!leased || stopping) Mono.just(strict) else Mono.justOrEmpty(take(key,request,attempts))
            }.repeatWhenEmpty { it }.filter { it.prepaid() }
        }
    }

    private fun take(key: PrepaidQuoteKey, request: WalletReservation.Request, attempts: GatewayAttempts): WalletReservation.Grant? {
        while (true) {
            val quote = quotes[key] ?: return null
            val block = quote.current ?: return null
            val now = System.nanoTime()
            val grant = block.spend(attempts,now)
            if (grant != null) {
                if (quote.standby == null && block.beginPrefetch(now)) prefetch(block,request)
                return grant
            }
            // A late Sunday request cannot retire a usable Monday grant.
            if (!block.sealed && !block.expired(now) && !block.containsRequest(attempts.startedAt) &&
                !block.precedesRequestWeek(attempts.startedAt)) return strict
            block.close()
            quotes.replace(key,quote,Quote(current=quote.standby, flight=quote.flight))
        }
    }

    private fun prefetch(block: LocalPrepaidLease, request: WalletReservation.Request) {
        acquire(block.key,request,block).subscribe({ installed ->
            if (!installed) block.deferPrefetch(errorQuiet)
        }, { error ->
            block.deferPrefetch(if (confirmedBusy(error)) busyBackoff else errorQuiet)
            log.debug("Prepaid lease renewal deferred team={} cause={} rootCause={}", block.key.team,error.javaClass.simpleName,error.rootCauseType())
        })
    }

    private fun acquire(key: PrepaidQuoteKey, request: WalletReservation.Request, observed: LocalPrepaidLease?): Mono<Boolean> = Mono.defer {
        if (stopping) return@defer Mono.just(false)
        slot?.requireReady()
        val snapshot = quotes[key]
        if (snapshot?.hasReplacement(observed) == true) return@defer Mono.just(true)
        snapshot?.flight?.let { if (System.nanoTime() < it.keepUntil) return@defer it.load }
        val quote = quotes.compute(key) { _, previous ->
            val state = previous ?: Quote()
            if (stopping || state.hasReplacement(observed) || state.flight?.let { System.nanoTime() < it.keepUntil } == true)
                previous
            else state.copy(flight=prepare(key,request))
        }
        if (stopping || quote == null) Mono.just(false)
        else if (quote.hasReplacement(observed)) Mono.just(true) else requireNotNull(quote.flight).load
    }

    private fun prepare(key: PrepaidQuoteKey, request: WalletReservation.Request): PreparedAcquire {
        val id = GatewayRequestId.createUuid(Instant.now())
        val owned = WalletReservation.Request(request.teamId(), request.requestId(), request.publicModel(), request.api(),
            request.endpointIds(), request.acceptedAt(), holder, request.keyId(), request.requestedMaxOutputTokens(), request.bodyBytes())
        val call = Mono.defer {
            val started = System.nanoTime()
            var sent = started
            Mono.defer {
                sent = System.nanoTime()
                http.post().uri("/internal/billing/wallet/leases/acquire").bodyValue(PrepaidLease.Acquire(id,owned,slot?.writer?.epoch,slot?.writer?.fence()))
                    .retrieve().bodyToMono(PrepaidLease.Grant::class.java)
                    .switchIfEmpty(Mono.error { IllegalStateException("Control returned an empty prepaid lease") })
            }.onErrorMap(WebClientResponseException::class.java) { error ->
                if (error.statusCode.is4xxClientError)
                    quotes.computeIfPresent(key) { _, q -> if (q.flight?.id == id) q.copy(flight=null).orNull() else q }
                admissionFailure(error)
            }.retryWhen(retryBusy).timeout(acquireTimeout)
                // A late response that lost the timeout race must never reinstall a spendable block.
                .map { grant -> install(key,id,grant,sent) }
                .onErrorMap({ it !is ResponseStatusException }, ::admissionFailure)
                .doOnError { error -> log.warn("Prepaid grant failed leaseId={} elapsedMs={} cause={} rootCause={}", id,
                    (System.nanoTime()-started)/1_000_000, (error as? GatewayAdmissionFailure)?.failureCode ?: error.javaClass.simpleName,
                    error.rootCauseType()) }
        }
            // Callers for the same quote share the grant and its retries. Cancellation of a caller cannot lose
            // its committed grant. Transport failures retry the same ID after a short quiet interval.
            .cache({ Duration.ofMinutes(2) }, { if (confirmedBusy(it)) Duration.ZERO else errorQuiet }, { Duration.ZERO })
        return PreparedAcquire(id,call)
    }

    private fun install(key: PrepaidQuoteKey,id: UUID,grant: PrepaidLease.Grant,sent: Long): Boolean {
        if (grant.decision() == "strict") {
            val delay = if (grant.strictReason() == "team_cap") minOf(settings.heartbeat,errorQuiet) else settings.heartbeat
            quotes[key]?.flight?.takeIf { it.id == id }?.keepUntil = System.nanoTime() + delay.toNanos()
            if (nextStrictWarning.claimWarningSecond())
                log.warn("prepaid_lease_strict team={} cooldownMs={} reason={}", key.team, delay.toMillis(), grant.strictReason())
            return false
        }
        require(grant.decision() == "leased" && grant.leaseId() == id)
        val received = System.nanoTime()
        val block = LocalPrepaidLease(key,grant,holder,sent,received)
        val prior = blocks.putIfAbsent(id,block)
        var installed = false
        // One map transition publishes the grant and releases its flight. An HTTP replay must
        // never replace the spend counter, including while a sealed block awaits its return ACK.
        quotes.computeIfPresent(key) { _, state ->
            val flight = state.flight
            if (flight?.id != id) return@computeIfPresent state
            if (prior != null || flight.recalled || stopping || block.expired(received) || state.standby != null) {
                installed = prior != null && !prior.sealed && (prior === state.current || prior === state.standby)
                return@computeIfPresent state.copy(flight=null).orNull()
            }
            installed = true
            if (state.current == null) Quote(current=block) else Quote(state.current,block)
        }
        if (!installed && prior == null) block.close()
        return installed
    }

    private fun admissionFailure(error: Throwable): Throwable {
        if (error !is WebClientResponseException) return GatewayAdmissionFailure.control("wallet_lease","Prepaid lease unavailable",error)
        if (error.statusCode.is4xxClientError) return ResponseStatusException(error.statusCode,"Key or wallet does not permit spending",error)
        return GatewayAdmissionFailure.wallet(error,"wallet_lease")
    }

    @Scheduled(fixedDelayString = "\${gateway.prepaid-lease.heartbeat}")
    fun heartbeat(): Mono<Void> = Mono.defer {
        val now = System.nanoTime()
        quotes.keys.forEach { key -> quotes.computeIfPresent(key) { _, state -> sweep(state,now) } }
        if (stopping || blocks.isEmpty()) return@defer Mono.empty()
        // A healthy holder returns a recalled block immediately in a second HTTP request.
        sync().flatMap { recall -> if (recall) sync().then() else Mono.empty() }
            .onErrorResume { e -> log.warn("Prepaid lease heartbeat deferred cause={} rootCause={}",e.javaClass.simpleName,e.rootCauseType()); Mono.empty() }
    }

    private fun sweep(state: Quote, now: Long): Quote? {
        val active = state.current
        val spare = state.standby
        // A standby has no spends of its own. Activity on the consuming block keeps the pair warm.
        if (active != null && now - active.lastUseNanos >= settings.idleTimeout.toNanos()) {
            active.close()
            spare?.close()
            state.flight?.recalled = true
        }
        if (active != null && (active.expired(now) || active.exhausted())) active.close()
        if (spare?.expired(now) == true) spare.close()
        val current = active?.takeUnless { it.sealed }
        val standby = spare?.takeUnless { it.sealed }
        val flight = state.flight?.takeIf { now < it.keepUntil }
        if (current === active && standby === spare && flight === state.flight) return state.orNull()
        return Quote(current ?: standby, if (current == null) null else standby, flight).orNull()
    }

    private fun recall(ids: List<UUID>): Boolean {
        if (ids.isEmpty()) return false
        val recalled = ids.toHashSet()
        // A heartbeat may name a committed grant before its acquire response reaches this JVM.
        // Fence that flight and both locally buffered blocks in the same quote transition.
        quotes.keys.forEach { key ->
            quotes.computeIfPresent(key) { _, q ->
                if (q.current?.id !in recalled && q.standby?.id !in recalled && q.flight?.id !in recalled) q
                else {
                    q.current?.close()
                    q.standby?.close()
                    q.flight?.recalled = true
                    Quote(flight=q.flight).orNull()
                }
            }
        }
        ids.forEach { blocks[it]?.close() }
        return true
    }

    private fun sync(): Mono<Boolean> = Mono.defer {
        val returns = blocks.values.mapNotNull { it.unused() }
        if (returns.isEmpty()) return@defer reportReturns(returns)
        val liveWeek = billingWeekStart(Instant.now())
        val byWeek = returns.groupBy {
            billingWeekStart(requireNotNull(GatewayRequestId.createdAt(it.leaseId())))
        }
        if (byWeek.keys.singleOrNull() == liveWeek) return@defer reportReturns(returns)
        // A detached historical week returns 503 until restored. The live heartbeat must still receive
        // its own ACK and recall list, even when all final returns belong to that cold week.
        val weeks = listOf(liveWeek) + (byWeek.keys - liveWeek).sortedDescending()
        Flux.fromIterable(weeks).concatMap { week ->
            reportReturns(byWeek[week].orEmpty()).onErrorResume { error ->
                log.warn("Prepaid lease returns deferred ledgerWeek={} cause={} rootCause={}",week,error.javaClass.simpleName,error.rootCauseType())
                Mono.just(false)
            }
        }.reduce(false) { any,recall -> any || recall }
    }

    private fun reportReturns(returns: List<PrepaidLease.Returned>): Mono<Boolean> {
        val input = PrepaidLease.Heartbeat(holder,returns,slot?.writer?.epoch,slot?.writer?.fence())
        return http.post().uri("/internal/billing/wallet/leases/heartbeat").bodyValue(input).retrieve()
            .bodyToMono(PrepaidLease.HeartbeatReply::class.java).timeout(settings.heartbeatTimeout)
            .map { reply ->
                returns.forEach { returned -> blocks.remove(returned.leaseId()) }
                recall(reply.recall())
            }
    }

    @EventListener
    fun shutdown(event: ContextClosedEvent) {
        if (event.applicationContext !== context) return
        slot?.drain()
        stopping = true
        if (slot == null) returnUnused()
    }

    @EventListener fun slotDrained(event: org.zooway.common.slots.SlotDrained) {
        if (slot?.writer?.epoch != event.grant.epoch) return
        returnUnused()
        check(blocks.isEmpty()) { "Unacknowledged prepaid returns for drained slot" }
    }

    private fun returnUnused() {
        // Cached in-flight acquires outlive a cancelled HTTP client. Wait for their replies so that
        // a grant received during graceful shutdown also gets an authenticated, idempotent return.
        val loads = quotes.values.mapNotNull { it.flight?.load?.onErrorReturn(false) }
        val giveBack = Flux.fromIterable(loads).flatMap({ it },32).then(Mono.defer {
            blocks.values.forEach(LocalPrepaidLease::close)
            if (blocks.isEmpty()) Mono.empty() else sync().then()
        })
        runCatching { giveBack.block(acquireTimeout.plus(settings.heartbeatTimeout).plusMillis(200)) }
            .onFailure { log.warn("Prepaid lease returns await expiry after shutdown cause={} rootCause={}",it.javaClass.simpleName,it.rootCauseType()) }
    }
}
