package org.zooway.gateway.customerrate

import org.zooway.common.billing.BillingMode
import org.zooway.common.id.UuidV7
import org.zooway.gateway.http.GatewayAdmissionFailure

import org.zooway.common.config.HttpClientPools
import org.zooway.common.access.AccessSnapshot
import org.zooway.common.access.CustomerRates
import org.zooway.common.billing.measurement.InferenceMeasure
import org.zooway.common.billing.RealtimeFunding
import org.zooway.common.billing.WalletReservation
import org.zooway.common.billing.estimateChatInputTokens
import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.InferenceApi
import org.zooway.common.media.MediaApi
import org.zooway.gateway.config.GatewayAccountSettings
import jakarta.annotation.PreDestroy
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import org.slf4j.LoggerFactory
import org.springframework.boot.web.server.Ssl
import org.springframework.boot.web.server.autoconfigure.ServerProperties
import org.springframework.boot.web.server.reactive.context.ReactiveWebServerInitializedEvent
import org.springframework.context.ApplicationContext
import org.springframework.context.event.EventListener
import org.springframework.core.ParameterizedTypeReference
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import reactor.core.Disposable
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono

@Component
internal class CustomerRateAdmission(pools: HttpClientPools, settings: GatewayAccountSettings, private val server: ServerProperties,
                                     private val context: ApplicationContext) {
    private val boot=UuidV7.create()
    private val callbackUrl = settings.rateCallbackUrl.trim()
    @Volatile private var heartbeat: CustomerRates.Heartbeat? = null
    private val http=pools.controlClient().baseUrl(settings.controlUrl.toString())
        .defaultHeaders { it.setBearerAuth(settings.serviceToken) }
        .codecs { it.defaultCodecs().maxInMemorySize(settings.maxSnapshotSize.toBytes().toInt()) }.build()
    private val timeout=settings.timeout
    private val window=CustomerRateWindow()
    private val log=LoggerFactory.getLogger(javaClass)
    private val jobs=ArrayList<Disposable>()
    private val sessions=ConcurrentHashMap<String,RealtimeFunding>()
    @Volatile private var clients: Map<UUID,AccessSnapshot.Client> = emptyMap()
    private var loading: Mono<Void>? = null
    @Volatile private var retryAfter=0L

    fun installKeys(keys: Collection<AccessSnapshot.Client>) { clients=keys.associateBy { it.keyId() } }

    fun hasTokenLimit(client: AccessSnapshot.Client) = window.hasTokenLimit(client)

    @EventListener
    fun start(event: ReactiveWebServerInitializedEvent) {
        if (event.applicationContext !== context) return
        heartbeat = CustomerRates.Heartbeat(boot, callbackUrl, event.webServer.port, Ssl.isEnabled(server.ssl))
        jobs += Flux.interval(Duration.ZERO,Duration.ofSeconds(1)).onBackpressureDrop().concatMap {
            sessions.entries.removeIf { entry -> entry.value.startedAt().toEpochMilli()+305_000<System.currentTimeMillis() }
            ready().onErrorResume { error ->
                log.warn("Customer rate allocation unavailable: {}",error.javaClass.simpleName)
                Mono.empty()
            }
        }.subscribe()
        jobs += Flux.interval(Duration.ofSeconds(1)).onBackpressureDrop().concatMap {
            Flux.fromIterable(window.pending().chunked(256)).concatMap { ids ->
                http.post().uri("/internal/accounts/customer-rates/actual").bodyValue(ids).retrieve()
                    .bodyToMono(object: ParameterizedTypeReference<Map<String,Long>>() {}).timeout(timeout)
                    .doOnNext(window::actual)
            }.onErrorResume { Flux.empty() }.then()
        }.subscribe()
    }

    @PreDestroy fun stop() { jobs.forEach(Disposable::dispose) }

    // Only creation/replacement of the shared publisher is serialized. Subscription and network I/O happen outside.
    private fun ready(): Mono<Void> = if (window.valid()) Mono.empty() else refresh()

    @Synchronized private fun refresh(): Mono<Void> {
        if (window.valid()) return Mono.empty()
        val pod = heartbeat ?: return Mono.empty()
        loading?.let { return it }
        if (System.nanoTime()<retryAfter) return Mono.empty()
        fun read()=Mono.defer {
            val started=System.nanoTime()
            http.post().uri("/internal/accounts/customer-rates/window").bodyValue(pod).retrieve()
                .bodyToMono(CustomerRates.Snapshot::class.java).timeout(timeout).flatMap { plan ->
                    val remaining=(plan.bucket+1)*CustomerRates.WINDOW_MS-plan.nowMs
                    window.install(plan,started+Duration.ofMillis(remaining).toNanos())
                    // The conservative clock can expire one network round trip before PG enters the next bucket.
                    if (window.valid()) Mono.just(true) else Mono.delay(Duration.ofMillis(remaining.coerceIn(0,1000)+2)).then(Mono.empty())
                }
        }
        val fetch=read().repeatWhenEmpty(1) { completed -> completed }.then().doOnError { retryAfter=System.nanoTime()+Duration.ofSeconds(1).toNanos() }
            .doFinally { synchronized(this) { loading=null } }.cache()
        loading=fetch
        return fetch
    }

    fun rejected(id: String,error: Throwable) {
        val status=(error as? ResponseStatusException)?.statusCode?.value()
        if (status in setOf(400,401,402,403,422,429) ||
            (error as? org.zooway.gateway.http.GatewayAdmissionFailure)?.failureCode == WalletReservation.BUSY)
            window.actual(mapOf(id to 0L))
    }

    fun requestCheck(client: AccessSnapshot.Client): Mono<Void>? {
        if (BillingMode.current == BillingMode.OFF && window.hasTokenLimit(client))
            return Mono.error(GatewayAdmissionFailure("customer_rate", "BILLING_MODE_TPM_INCOMPATIBLE",
                "Actual-token TPM limits require metering", status = HttpStatus.CONFLICT))
        if (!window.hasRequestLimit(client)) return null
        return ready().onErrorResume { Mono.empty() }.then(Mono.fromRunnable { window.request(client) })
    }

    fun estimate(req: WalletReservation.Request,fileTokens: Long?=null): Mono<WalletReservation.Request> = Mono.defer {
        if (MediaApi.entries.any { it.id==req.api() && it!=MediaApi.ARK_VIDEO }) return@defer Mono.just(req)
        val id=req.keyId() ?: return@defer Mono.just(req)
        val client=clients[id] ?: throw ResponseStatusException(HttpStatus.UNAUTHORIZED,"Model key unavailable")
        if (client.teamId()!=req.teamId()) throw ResponseStatusException(HttpStatus.FORBIDDEN,"Different token reservation owner")
        if (!window.hasTokenLimit(client)) return@defer Mono.just(req)
        ready().onErrorResume { Mono.empty() }.then(Mono.fromSupplier {
            var rated=req
            val estimate=window.tokens(client,listOf(req.requestId())) { bounds ->
                rated=withChatOutputLimit(req,bounds)
                estimate(rated,client,bounds,fileTokens)
            }
            rated.withRateEstimate(estimate.takeIf { it>=0 })
        })
    }

    private fun withChatOutputLimit(req: WalletReservation.Request, bounds: Map<String, CustomerRates.Bound>): WalletReservation.Request {
        if (ChatApi.entries.none { it.profile == req.api() }) return req
        val max = req.endpointIds().minOf { bounds[it]?.output?.takeIf { n -> n > 0 } ?: missingBound() }
        return req.withOutputLimit(minOf(req.requestedMaxOutputTokens() ?: max, max))
    }

    fun open(s: RealtimeFunding): Mono<RealtimeFunding> = Mono.defer {
        val c=clients[s.key()] ?: throw ResponseStatusException(HttpStatus.UNAUTHORIZED)
        if (!window.hasTokenLimit(c)) return@defer Mono.just(s)
        ready().onErrorResume { Mono.empty() }.then(Mono.fromSupplier {
            val cost=window.realtimeTokens(c,listOf(s.holdId(1)))
            if (cost<0) s else s.withRateBoot(boot).also { sessions[s.requestId()]=it }
        })
    }

    fun arm(t: CustomerRates.Turn): Mono<Void> = Mono.defer {
        val s=sessions[t.session]
        if (t.boot!=boot || s==null || s.attemptId()!=t.attempt || t.first<1 || t.last<t.first || t.last-t.first>=1024)
            throw ResponseStatusException(HttpStatus.CONFLICT,"Unknown Realtime rate authorization")
        val c=clients[s.key()] ?: throw ResponseStatusException(HttpStatus.UNAUTHORIZED)
        ready().onErrorResume { Mono.empty() }.then(Mono.fromRunnable {
            window.realtimeTokens(c,(t.first..t.last).map(s::holdId))
        })
    }

    private fun estimate(req: WalletReservation.Request,c: AccessSnapshot.Client,bounds: Map<String,CustomerRates.Bound>,fileTokens: Long?): Long {
        val api=req.api()
        if (api=="openai-batch") return fileTokens?.takeIf { it>0 } ?: missingBound()
        if (MediaApi.entries.any { it.id==api && it!=MediaApi.ARK_VIDEO }) return -1
        val selected=req.endpointIds().map { bounds[it] ?: missingBound() }
        if (api==MediaApi.ARK_VIDEO.id) return selected.single().video.takeIf { it>0 } ?: missingBound()
        if (InferenceApi.recognizes(api)) {
            val evidence=req.inference() ?: missingBound()
            if (api==InferenceApi.EMBEDDINGS.id && evidence.basis()==InferenceMeasure.Basis.TOKEN_IDS) return evidence.quantity()
            val bound=selected.single()
            val input=bound.input.takeIf { it>0 } ?: missingBound()
            // Tokenization and provider-side expansion can vary by endpoint. Inputs represented as text or recordings
            // cannot be charged as if one UTF-8 byte or one second were a proven token count.
            val output=if(api in setOf(InferenceApi.TRANSCRIPTIONS.id,InferenceApi.TRANSLATIONS.id,InferenceApi.SPEECH.id))
                bound.output.takeIf { it>0 } ?: missingBound() else 0L
            return saturate((input.toBigInteger()+output.toBigInteger())*evidence.inputs().toBigInteger())
        }
        if (ChatApi.entries.none { it.profile==api }) missingBound()
        return estimateChatTpm(req, selected, c.retryEnabled())
    }
}

/** TPM covers each possible attempt. Without retries even a busy first candidate can be skipped. */
internal fun estimateChatTpm(req: WalletReservation.Request, candidates: List<CustomerRates.Bound>, retry: Boolean): Long {
    val costs = candidates.map { bound ->
        if (bound.output <= 0 || bound.input <= 0) missingBound()
        val output = minOf(req.requestedMaxOutputTokens() ?: bound.output, bound.output)
        if (output <= 0) missingBound()
        estimateChatInputTokens(req.bodyBytes(), bound.input).toBigInteger() + output.toBigInteger()
    }
    return saturate(if (retry) costs.fold(java.math.BigInteger.ZERO, java.math.BigInteger::add) else costs.max())
}

private fun saturate(value: java.math.BigInteger) = value.min(Long.MAX_VALUE.toBigInteger()).toLong()
private fun missingBound(): Nothing = throw ResponseStatusException(HttpStatus.FORBIDDEN,"No token estimate for this rate-limited model operation")
