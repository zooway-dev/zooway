package org.zooway.gateway.billing

import org.zooway.common.config.HttpClientPools
import org.zooway.common.billing.BillingMode
import org.zooway.common.billing.mq.BillingMqNode
import org.zooway.common.billing.mq.BillingMqUnavailable
import org.zooway.common.billing.measurement.InferenceMeasure
import org.zooway.common.media.MediaPrepaidLimits
import org.zooway.common.billing.RealtimeFunding
import org.zooway.common.billing.WalletReservation
import org.zooway.common.catalog.InferenceApi
import org.zooway.common.catalog.ChatApi
import org.zooway.common.delegation.HttpReply
import org.zooway.common.delegation.TRIAL_OUTPUT_TOKENS
import org.zooway.gateway.config.GatewayAccountSettings
import org.zooway.gateway.config.GatewayNodeSettings
import org.zooway.gateway.control.controlRequestTrace
import org.zooway.gateway.http.GatewayAdmissionFailure
import org.zooway.gateway.observability.GatewayAttempts
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.client.WebClientResponseException
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Mono

@Component
class WalletAdmission internal constructor(
    private val rates: org.zooway.gateway.customerrate.CustomerRateAdmission,
    private val leases: PrepaidLeaseClient,
    pools: HttpClientPools, accountsConfig: GatewayAccountSettings, nodeConfig: GatewayNodeSettings
) {
    private val token = accountsConfig.serviceToken
    private val timeout = accountsConfig.timeout
    private val instance = nodeConfig.instanceId

    private val log = LoggerFactory.getLogger(javaClass)
    private val nextTransportWarning = AtomicLong(System.nanoTime())
    private val http = pools.walletClient().baseUrl(accountsConfig.controlUrl.toString()).filter(controlRequestTrace)
        .defaultHeaders { it.setBearerAuth(token) }.build()

    internal fun chat(
        team: UUID, model: String, api: String, candidates: List<String>, attempts: GatewayAttempts,
        requestedMaxOutputTokens: Long?, bodyBytes: Long?, webSearch: Boolean, catalogRevision: Long?, dispatch: (Long?) -> Mono<Void>,
    ): Mono<Void> {
        val client = attempts.client
        // Only the single-use loopback ticket supplies this grant. Keep all configured TPM limits.
        val trial = attempts.siteTrial
        if (trial != null) {
            val target = trial.target
            if (attempts.diagnosticRequestId == null || client?.keyId() != trial.identity.keyId || team != trial.identity.teamId ||
                target.publicModel != model || target.protocol != api || candidates.singleOrNull() != target.endpointId || webSearch)
                return Mono.error(ResponseStatusException(HttpStatus.FORBIDDEN))
            val cap = minOf(TRIAL_OUTPUT_TOKENS.toLong(), target.outputCap)
            if (BillingMode.current == BillingMode.OFF || !rates.hasTokenLimit(client)) return dispatch(cap)
            val meter = WalletReservation.Request(team, attempts.current.requestId(), model, api, candidates,
                attempts.startedAt, instance, trial.identity.keyId, cap, bodyBytes, null, null, false, catalogRevision)
            return rates.estimate(meter).flatMap { dispatch(minOf(cap, it.requestedMaxOutputTokens() ?: cap)) }
        }
        if (BillingMode.current == BillingMode.OFF) return dispatch(null)
        // Internal use is fixed at team creation. Commercial terms and Key budgets can change between snapshots.
        if (client != null && !rates.hasTokenLimit(client) && (BillingMode.current == BillingMode.USAGE_ONLY ||
                client.internalChatWithoutHold() && attempts.diagnosticRequestId == null)) return dispatch(null)
        val request = WalletReservation.Request(team, attempts.current.requestId(), model, api, candidates,
            attempts.startedAt, instance, attempts.client?.keyId(), requestedMaxOutputTokens, bodyBytes, null, null, webSearch, catalogRevision)
        if (BillingMode.current == BillingMode.USAGE_ONLY) return rates.estimate(request).flatMap { rated ->
            dispatch(rated.requestedMaxOutputTokens().takeIf { rated.rateEstimate() != null })
        }
        // A full-window image and a search share the same token estimate, but only search has a per-call fee.
        // A reusable lease carries no catalog revision. Quote a mixed request once for its exact candidates.
        val leaseEligible = catalogRevision == null && !webSearch && client?.prepaidLeaseChat() == true && !rates.hasTokenLimit(client) &&
            attempts.diagnosticRequestId == null && api != ChatApi.SYSTEM_ONE.profile
        return rates.estimate(request).flatMap { rated ->
            val eligible = leaseEligible && rated.rateEstimate() == null
            val immediate = if (eligible) leases.trySpend(rated, attempts) else null
            if (immediate?.prepaid() == true) return@flatMap dispatch(immediate.maxOutputTokens())

            val refill = if (eligible && immediate == null) leases.spend(rated, attempts) else Mono.empty()
            refill.map { ChatFunds(it, true) }.switchIfEmpty(Mono.defer {
                authorize("/internal/billing/wallet/reserve", rated).map { ChatFunds(it, false) }
            }).doOnError { rates.rejected(rated.requestId(), it) }.flatMap { (grant, leased) ->
                when {
                    leased -> dispatch(grant.maxOutputTokens())
                    !grant.prepaid() -> dispatch(rated.requestedMaxOutputTokens().takeIf { rated.rateEstimate() != null })
                    else -> dispatchReserved(request, attempts, grant, dispatch)
                }
            }
        }
    }

    private fun dispatchReserved(request: WalletReservation.Request, attempts: GatewayAttempts, grant: WalletReservation.Grant,
                                 dispatch: (Long?) -> Mono<Void>): Mono<Void> {
        fun releaseUnused(): Mono<Void> = if (attempts.sealDispatch()) Mono.empty() else release(request)
        return Mono.usingWhen(Mono.just(grant), { held ->
            val limit = held.maxOutputTokens()
            if (limit == null || limit <= 0) Mono.error(unavailable()) else dispatch(limit)
        }, { releaseUnused() }, { _, _ -> releaseUnused() }, { releaseUnused() })
    }

    private data class ChatFunds(val grant: WalletReservation.Grant, val leased: Boolean)

    internal fun <T : HttpReply> media(team: UUID, model: String, api: String, endpoint: String, attempts: GatewayAttempts, keyId: UUID?,
                       inference: InferenceMeasure? = null, batchItem: Boolean = false,
                       dispatch: (MediaPrepaidLimits?) -> Mono<T>): Mono<T> {
        if (BillingMode.current == BillingMode.FULL && BillingMqNode.active?.admit() == false) return Mono.error(BillingMqUnavailable())
        val acceptedAt = Instant.ofEpochMilli(attempts.startedAt.toEpochMilli())
        val request = WalletReservation.Request(team, attempts.current.requestId(), model, api, listOf(endpoint), acceptedAt, instance,
            keyId, null, null, inference)
        if (!batchItem && BillingMode.current != BillingMode.FULL) {
            return if (BillingMode.current == BillingMode.OFF) dispatch(null)
                else rates.estimate(request).flatMap { dispatch(null) }
        }
        fun releaseIfUnsent(): Mono<Void> = if (attempts.sealDispatch()) Mono.empty() else release(request)
        val path = if (batchItem) "/internal/media-batches/items/${attempts.current.requestId()}/dispatch?attempt=${attempts.current.attemptId()}"
                   else "/internal/billing/wallet/reserve"
        val work = reserve(request,path).flatMap { grant ->
            if (!grant.prepaid()) return@flatMap dispatch(null)
            val limits = grant.mediaLimits() ?: return@flatMap Mono.error(unavailable())
            if (!attempts.beginDispatch()) return@flatMap Mono.error(unavailable())
            // After this point an async create may already be in the durable recovery queue.
            // A Protocol preflight rejection also certifies that the provider call never started.
            dispatch(limits).flatMap { reply ->
                if (reply.notDispatched) {
                    attempts.confirmNotDispatched()
                    release(request).thenReturn(reply)
                } else Mono.just(reply)
            }
        }
        // A deadline or lost reply may interrupt reserve after its database transaction commits.
        // Fence the request while it is still in admission. A persisted async create can outlive this HTTP call.
        return Mono.usingWhen(Mono.just(request), { work }, { Mono.empty<Void>() }, { _, error ->
            if (error is BillingMqUnavailable) attempts.confirmNotDispatched()
            val failure = error as? ResponseStatusException
            val peer = error.cause as? WebClientResponseException
            if (BillingMode.current == BillingMode.FULL && (failure as? GatewayAdmissionFailure)?.failureCode != WalletReservation.BUSY &&
                failure?.statusCode?.is5xxServerError == true && peer?.statusCode?.is4xxClientError != true)
                releaseIfUnsent() else Mono.empty<Void>()
        }, { if (BillingMode.current == BillingMode.FULL) releaseIfUnsent() else Mono.empty<Void>() })
    }

    /** File lookups, cancellations and task polling use their original binding and acquire no new spending authority. */
    internal fun authorizeNative(team: UUID, model: String, api: String, endpoint: String): Mono<Void> =
        Mono.deferContextual { context ->
            val attempts = context.get<GatewayAttempts>(GatewayAttempts::class.java)
            val request = WalletReservation.Request(team, attempts.current.requestId(), model, api, listOf(endpoint), attempts.startedAt, instance, attempts.client?.keyId())
            reserve(request).flatMap { grant ->
                if (grant.prepaid()) release(request).then(Mono.error(unavailable())) else Mono.empty<Void>()
            }
        }

    internal fun realtime(session: RealtimeFunding, dispatch: (RealtimeFunding.Limits?) -> Mono<Void>): Mono<Void> {
        if (BillingMode.current == BillingMode.OFF) return dispatch(null)
        val first = WalletReservation.Request(session.team(),session.holdId(1),session.model(),RealtimeFunding.API,
            listOf(session.endpoint()),session.startedAt(),instance,session.key())
        fun close(grant: WalletReservation.Grant): Mono<Void> = if (BillingMode.current == BillingMode.FULL && grant.prepaid()) release(first) else Mono.empty()
        return Mono.usingWhen(rates.open(session).flatMap {
            if (BillingMode.current == BillingMode.USAGE_ONLY && it.rateBoot() == null)
                Mono.just(WalletReservation.Grant(false, null, null, null))
            else authorize("/internal/billing/realtime/open",it).doOnError { e -> rates.rejected(first.requestId(),e) }
        }, { dispatch(if (it.prepaid()) requireNotNull(it.realtimeLimits()) else null) },
            ::close, { grant, _ -> close(grant) }, ::close)
    }

    private fun reserve(request: WalletReservation.Request, path: String = "/internal/billing/wallet/reserve") =
        rates.estimate(request).flatMap { authorize(path,it).doOnError { e -> rates.rejected(request.requestId(),e) } }

    private fun authorize(path: String, input: Any): Mono<WalletReservation.Grant> =
        http.post().uri(path).bodyValue(input).retrieve()
            .onStatus({ it.value() == 503 }) { response ->
                response.createException().map { cause -> GatewayAdmissionFailure.wallet(cause,"wallet_reserve") }
            }
            .onStatus({ it.value() == 422 && input is WalletReservation.Request && InferenceApi.recognizes(input.api()) }) {
                Mono.just(ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "Input cannot be measured for this prepaid tariff"))
            }
            .onStatus({ it.value()==429 }) { Mono.just(ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,"Customer token limit reached")) }
            .onStatus({ it.value() == 402 }) { Mono.just(ResponseStatusException(HttpStatus.PAYMENT_REQUIRED, "Insufficient available spending amount")) }
            .onStatus({ it.value()==401 || it.value()==403 }) { Mono.just(ResponseStatusException(it.statusCode(), "Key or spending policy does not permit this request")) }
            .bodyToMono(WalletReservation.Grant::class.java).switchIfEmpty(Mono.error { unavailable() }).timeout(timeout)
            .onErrorMap({ it !is ResponseStatusException }) {
                val failure = GatewayAdmissionFailure.control("wallet_reserve", "Prepaid billing authorization unavailable", it)
                if (nextTransportWarning.claimWarningSecond())
                    log.warn("wallet_control_failure stage={} cause={} rootCause={}", failure.stage, failure.failureCode, it.rootCauseType())
                failure
            }

    private fun release(request: WalletReservation.Request): Mono<Void> =
        http.post().uri("/internal/billing/wallet/reservations/{id}/release", request.requestId())
            .bodyValue(WalletReservation.Release(request.teamId())).retrieve().toBodilessEntity().timeout(timeout).then()
            .onErrorResume { error ->
                // The durable gateway outcome also certifies that dispatch never started.
                if (nextTransportWarning.claimWarningSecond())
                    log.warn("Wallet release awaiting reconciliation requestId={} cause={} rootCause={}",
                        request.requestId(), error.javaClass.simpleName, error.rootCauseType())
                Mono.empty()
            }

    private fun unavailable() =
        GatewayAdmissionFailure("wallet_reserve", "invalid_grant", "Prepaid billing authorization unavailable")
}
