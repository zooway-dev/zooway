package org.zooway.gateway.access

import org.zooway.common.config.HttpClientPools
import org.zooway.common.access.AccessSnapshot
import org.zooway.common.access.ModelApiProbe
import org.zooway.common.access.ModelKeyIdentity
import org.zooway.common.access.WebAudience
import org.zooway.common.access.WebSession
import org.zooway.common.access.WebSessionLookup
import org.zooway.common.catalog.ChatApi
import org.zooway.common.observability.AttemptRef
import org.zooway.gateway.api.paths.ChatEndpoints
import org.zooway.gateway.api.paths.ModelEndpoints
import org.zooway.gateway.config.GatewayAccountSettings
import org.zooway.gateway.control.controlRequestTrace
import org.zooway.gateway.customerconcurrency.CustomerConcurrencyAccess
import org.zooway.gateway.customerconcurrency.CustomerConcurrencyAdmission
import org.zooway.gateway.customerconcurrency.CustomerConcurrencyRules
import org.zooway.gateway.http.GatewayAdmissionFailure
import org.zooway.gateway.http.writeChatError
import org.zooway.gateway.observability.GatewayArchive
import org.zooway.gateway.observability.GatewayAttempts
import org.zooway.gateway.routing.CandidateOrder
import org.zooway.gateway.routing.GatewayModels
import org.zooway.gateway.routing.PublicModel
import jakarta.annotation.PostConstruct
import jakarta.annotation.PreDestroy
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import org.slf4j.LoggerFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.WebClientResponseException
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebFilterChain
import reactor.core.Disposable
import reactor.core.publisher.Mono
import reactor.util.context.ContextView
import tools.jackson.databind.ObjectMapper

internal fun readAccessSnapshot(response: org.springframework.web.reactive.function.client.ClientResponse,
                                recordSize: (Long, Boolean) -> Unit): Mono<AccessSnapshot> {
    if (!response.statusCode().is2xxSuccessful) return response.createError()
    var received = 0L
    val declared = response.headers().contentLength().orElse(0L)
    // Count original buffers including the chunk that crosses the codec's memory limit.
    return response.mutate().body { body -> body.doOnNext { received += it.readableByteCount() } }.build()
        .bodyToMono(AccessSnapshot::class.java)
        .doOnSuccess { recordSize(received,it != null) }
        .doOnError { recordSize(maxOf(received,declared),false) }
        .doOnCancel { recordSize(maxOf(received,declared),false) }
}

internal data class ModelAccess(val client: AccessSnapshot.Client, val endpoints: Map<String, Set<String>>?,
                               val customerRules: CustomerConcurrencyRules? = null, val pool: SelectedBusinessPool? = null) {
    val concurrency = CustomerConcurrencyAccess(client.keyId(), customerRules)

    fun candidates(model: PublicModel, api: String, nativeOnly: Boolean = false): List<String> {
        val configured = model.candidates(api, client.allowProtocolConversion() && !nativeOnly)
        val published = if (endpoints == null && api in chatProfiles) configured
            else configured.filter { it in endpoints?.get(api).orEmpty() }
        return pool?.endpoints?.filter(published.toHashSet()::contains) ?: published
    }

    fun requireChatCandidates(model: PublicModel, api: String, nativeOnly: Boolean = false): List<String> {
        val allowed = candidates(model, api, nativeOnly)
        if (allowed.isNotEmpty()) return allowed
        // A publication can move from A to B between independent account and catalog refreshes.
        // Only classify disjoint snapshots as temporary. Never route using either snapshot alone.
        val grant = endpoints?.get(api).orEmpty()
        if (grant.isNotEmpty() && (pool == null || pool.endpoints.any(grant::contains)) &&
            model.candidates(api, client.allowProtocolConversion() && !nativeOnly).isNotEmpty() &&
            model.candidates(api, allowProtocolConversion = true).none(grant::contains)) {
            throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Model routes are temporarily unavailable")
        }
        throw ResponseStatusException(HttpStatus.NOT_FOUND, "Model is unavailable on this API")
    }

    private companion object {
        val chatProfiles = ChatApi.entries.map { it.profile }.toSet()
    }
}

@Component
class ManagedAccess internal constructor(
    pools: HttpClientPools, accountsConfig: GatewayAccountSettings,
    private val customers: CustomerConcurrencyAdmission,
    private val rates: org.zooway.gateway.customerrate.CustomerRateAdmission,
    private val mapper: ObjectMapper,
    private val modelTickets: ModelTickets,
    private val reporting: org.zooway.common.config.LogReportingSettings,
    node: org.zooway.gateway.config.GatewayNodeSettings,
) {
    private val url = accountsConfig.controlUrl
    private val token = accountsConfig.serviceToken
    private val ttl = accountsConfig.snapshotTtl
    private val interval = accountsConfig.refreshInterval
    private val timeout = accountsConfig.timeout
    private val maxSize = accountsConfig.maxSnapshotSize
    private val errorBodyLimit = Math.toIntExact(node.requestBodyLimit.toBytes())

    private val trustedProxies = accountsConfig.trustedNetworks
    private data class View(val access: AccessSnapshot, val customerRules: Map<UUID, CustomerConcurrencyRules>,
                            val pools: BusinessPools, val readAt: Long, val networks: Map<UUID,List<org.zooway.common.access.IpNetwork>>,
                            val credential: ModelKeyCredential)
    private data class Authenticated(val client: AccessSnapshot.Client, val view: View)
    private val log = LoggerFactory.getLogger(javaClass)
    @Volatile private var snapshotBytes = 0L
    @Volatile private var lastSuccessSeconds = 0L
    private val nearLimit = java.util.concurrent.atomic.AtomicBoolean()
    internal fun snapshotMetrics(): Map<String, Long> {
        val bytes = snapshotBytes
        val limit = maxSize.toBytes()
        return mapOf("access_snapshot_response_bytes" to bytes, "access_snapshot_limit_bytes" to limit,
            "access_snapshot_capacity_percent" to (bytes.toDouble() * 100 / limit).toLong(),
            "access_snapshot_last_success_seconds" to lastSuccessSeconds)
    }

    private fun recordSize(bytes: Long, complete: Boolean) {
        snapshotBytes = bytes
        val high = bytes >= (maxSize.toBytes() * 4 + 4) / 5
        if (high && nearLimit.compareAndSet(false,true))
            log.warn("account_snapshot_near_limit bytes={} limit={}", bytes, maxSize.toBytes())
        else if (!high && complete) nearLimit.set(false)
    }

    private fun fetchSnapshot(): Mono<AccessSnapshot> = http.get().uri("/internal/accounts/access").exchangeToMono { response ->
        readAccessSnapshot(response,::recordSize)
    }

    private val http: WebClient
    private val affinity: GatewayAffinity
    @Volatile private var latest: View? = null
    private var refresher: Disposable? = null
    private val refreshInterval = interval ?: ttl.dividedBy(2)
    private val standardHeaders = ModelKeyCredential(emptyList())

    init {
        require(url.scheme in setOf("http", "https") && url.host != null && url.rawUserInfo == null &&
            url.rawQuery == null && url.rawFragment == null) { "Invalid account Control URL" }
        require(token.length in 32..512 && ttl.isPositive && timeout.isPositive && maxSize.toBytes() in 1..Int.MAX_VALUE.toLong()) {
            "Managed accounts require a service token, positive refresh interval, timeout and snapshot size"
        }
        require(refreshInterval.isPositive && refreshInterval < ttl) { "Account refresh interval must be positive and shorter than the snapshot TTL" }
        http = pools.controlClient().baseUrl(url.toString()).filter(controlRequestTrace).defaultHeaders { it.setBearerAuth(token) }
            .codecs { it.defaultCodecs().maxInMemorySize(maxSize.toBytes().toInt()) }.build()
        affinity = GatewayAffinity(http, accountsConfig)
    }

    // Periodic and first-use reads share one publisher. Never install an older access view on top of
    // a newer one, including the matching rate allocations and concurrency rules.
    private val refreshing = AtomicReference<Mono<AccessSnapshot>?>()

    private fun refreshSnapshot(): Mono<AccessSnapshot> = Mono.defer {
        val readAt = System.nanoTime()
        val load = fetchSnapshot()
            .switchIfEmpty(Mono.error { IllegalStateException("Empty access snapshot") }).timeout(timeout)
            .doOnNext { access ->
                val pools = BusinessPools(access.businessPools(), access.poolPreferences())
                val networks = access.keys().values.filter { it.allowedIps().isNotEmpty() }.associate { client ->
                    client.keyId() to client.allowedIps().map(org.zooway.common.access.IpNetwork::parse)
                }
                rates.installKeys(access.keys().values)
                latest = View(access, customers.installRules(access.customerConcurrencyLimits()), pools, readAt, networks,
                    ModelKeyCredential(access.additionalKeyHeaders()))
                lastSuccessSeconds = java.time.Instant.now().epochSecond
            }.doOnTerminate { refreshing.set(null) }.cache()
        refreshing.compareAndExchange(null, load) ?: load
    }

    @PostConstruct
    fun startRefresh() {
        refresher = refreshSnapshot().retryWhen(reactor.util.retry.Retry.fixedDelay(1, minOf(refreshInterval, java.time.Duration.ofSeconds(1)))
            .onRetryExhaustedThrow { _, signal -> signal.failure() })
        .onErrorResume { failure ->
            log.warn("Account snapshot unavailable ({})", failure.javaClass.simpleName)
            Mono.empty()
        }.repeatWhen { completed -> completed.delayElements(refreshInterval) }.subscribe()
    }

    @PreDestroy
    fun stopRefresh() {
        refresher?.dispose()
        affinity.close()
    }

    private fun snapshotProblem(view: View?) = when {
        view == null -> "not_loaded"
        System.nanoTime() - view.readAt >= ttl.toNanos() -> "expired"
        else -> null
    }

    internal val snapshotReady: Boolean get() = snapshotProblem(latest) == null

    private fun currentSnapshot(snapshot: View? = latest): View {
        snapshotProblem(snapshot)?.let { throw GatewayAdmissionFailure("account_snapshot", it, "Account authorization unavailable") }
        return requireNotNull(snapshot)
    }

    private fun AccessSnapshot.Client.matches(identity: ModelKeyIdentity) =
        keyId() == identity.keyId && teamId() == identity.teamId && userId() == identity.userId

    private fun installed(identity: ModelKeyIdentity, model: String? = null): Boolean {
        val view = latest ?: return false
        return snapshotProblem(view) == null && view.access.keys()[identity.digest]?.matches(identity) == true &&
            (model == null || model in view.access.teamModels()[identity.teamId].orEmpty())
    }

    // A read in progress can predate a new Key or team grant. Join it before starting at most one
    // fresh read on this Pod. This runs before issuing a ticket, never as a retry of a model POST.
    private fun refreshMissing(identity: ModelKeyIdentity, model: String? = null): Mono<Void> {
        val pending = refreshing.get()?.then() ?: Mono.empty<Void>()
        return pending.then(Mono.defer {
            if (installed(identity, model)) Mono.empty() else refreshSnapshot().then()
        }).timeout(timeout)
    }

    internal fun prepareDiagnostic(identity: ModelKeyIdentity, model: String?): Mono<Void> {
        if (installed(identity, model)) return Mono.empty()
        // A genuinely missing grant still goes through the normal authorization check and returns 403.
        return refreshMissing(identity, model).onErrorMap {
            GatewayAdmissionFailure.control("operator_diagnostics", "Control diagnostics unavailable", it)
        }
    }

    internal fun playground(session: WebSession, team: UUID, language: String?): Mono<ModelKeyIdentity> {
        if (session.audience != WebAudience.PORTAL) return Mono.error(ResponseStatusException(HttpStatus.UNAUTHORIZED))
        return http.post().uri(WebSession.PLAYGROUND, team)
            .headers { if (language != null) it.set(HttpHeaders.ACCEPT_LANGUAGE, language) }
            .bodyValue(WebSessionLookup(WebAudience.PORTAL, session.digest))
            .retrieve().bodyToMono(ModelKeyIdentity::class.java)
            .switchIfEmpty(Mono.error { IllegalStateException("Missing Playground identity") }).timeout(timeout)
            .flatMap { identity ->
                check(identity.userId == session.userId && identity.teamId == team)
                if (installed(identity)) return@flatMap Mono.just(identity)
                refreshMissing(identity).thenReturn(identity).doOnNext { check(installed(it)) }
            }.onErrorMap { error ->
                if (error is WebClientResponseException && error.statusCode.value() in setOf(401, 403, 404))
                    ResponseStatusException(error.statusCode)
                else GatewayAdmissionFailure.control("playground", "Playground authorization unavailable", error)
            }
    }

    private fun addressProbe(exchange: ServerWebExchange): Mono<Void>? {
        val headers = exchange.request.headers
        val challenge = headers[ModelApiProbe.CHALLENGE]?.singleOrNull() ?: return null
        if ((latest?.credential ?: standardHeaders).present(headers)) return null
        val probeKey = latest?.access?.modelApiProbeKey() ?: return null
        val receipt = ModelApiProbe.receipt(probeKey, challenge) ?: return null
        exchange.response.statusCode = HttpStatus.UNAUTHORIZED
        exchange.response.headers.set(ModelApiProbe.RECEIPT, receipt)
        exchange.response.headers.cacheControl = "no-store"
        return exchange.response.setComplete()
    }

    internal fun authenticate(exchange: ServerWebExchange, chain: WebFilterChain, path: String): Mono<Void> {
        if (path == ModelEndpoints.MODELS && exchange.request.method == HttpMethod.HEAD) {
            addressProbe(exchange)?.let { return it }
        }
        return Mono.deferContextual { context ->
            val attempts = context.get<GatewayAttempts>(GatewayAttempts::class.java)
            val auth: Authenticated
            val check: Mono<Void>?
            try {
                auth = authenticateKey(exchange)
                // A locally rejected RPM request still belongs to the authenticated Key.
                attempts.client = auth.client
                check = rates.requestCheck(auth.client)
            } catch (error: ResponseStatusException) {
                return@deferContextual reject(exchange, path, context, error)
            }
            fun forward(grant: Authenticated): Mono<Void> {
                attempts.diagnosticRequestId = exchange.getAttribute<DiagnosticDispatch>(DiagnosticDispatch.attribute)?.parentRequestId
                val clean = exchange.mutate().request { it.headers(grant.view.credential::strip) }.build()
                return chain.filter(GatewayArchive.attach(clean, attempts, grant.client, reporting.captureMode))
                    .contextWrite { it.put(Authenticated::class.java, grant) }
            }
            if (check == null) forward(auth) else check.thenReturn(auth)
                .onErrorResume(ResponseStatusException::class.java) { reject(exchange, path, context, it).then(Mono.empty()) }
                .flatMap(::forward)
        }
    }

    private fun authenticateKey(exchange: ServerWebExchange): Authenticated {
        val dispatch = modelTickets.consume(exchange)
        val view = currentSnapshot()
        val keys = view.access.keys()
        val client = if (dispatch == null) view.credential.resolve(exchange.request.headers, keys) else {
            val internal = keys[dispatch.identity.digest]
            if (internal == null || !internal.matches(dispatch.identity) ||
                internal.expiresAt()?.isAfter(java.time.Instant.now()) == false) throw ResponseStatusException(HttpStatus.UNAUTHORIZED)
            internal
        }
        val authorized = when {
            dispatch !is DiagnosticDispatch -> view
            dispatch.trial?.target?.published == false -> view.copy(access = dispatch.privateTrial(view.access))
            dispatch.call.protocol in diagnosticMediaApis -> view.copy(access = dispatch.mediaPublication(view.access))
            else -> view
        }
        val networks = view.networks[client.keyId()]
        if (networks != null && !allowedPeer(exchange.request, trustedProxies, networks))
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "Key source IP is not allowed")
        return Authenticated(client, authorized)
    }

    private fun reject(exchange: ServerWebExchange, path: String, context: ContextView, error: ResponseStatusException): Mono<Void> {
        val api = ChatEndpoints.identify(path) ?: return Mono.error(error)
        val attempt = context.get(AttemptRef::class.java)
        return captureRejected(exchange, attempt).then(Mono.defer { writeChatError(mapper, exchange.response, api, attempt, error) })
    }

    private fun captureRejected(exchange: ServerWebExchange, attempt: AttemptRef): Mono<Void> {
        if (reporting.captureMode != "errors-only" || exchange.request.method != HttpMethod.POST ||
            exchange.request.headers.contentLength > errorBodyLimit) return Mono.empty()
        return org.springframework.core.io.buffer.DataBufferUtils.join(exchange.request.body, errorBodyLimit).doOnNext { data ->
            try {
                val bytes = ByteArray(data.readableByteCount())
                data.read(bytes)
                org.zooway.common.observability.reporting.capture.InferenceLog.request(attempt, bytes, reporting.indexBodyText)
            } finally { org.springframework.core.io.buffer.DataBufferUtils.release(data) }
        }.then().timeout(timeout).onErrorResume { Mono.empty() }
    }

    private fun authenticated(context: ContextView): Authenticated =
        context.getOrDefault<Authenticated>(Authenticated::class.java, null) ?: throw ResponseStatusException(HttpStatus.UNAUTHORIZED)

    private fun <T : Any> withAccess(use: (AccessSnapshot.Client, View) -> T): Mono<T> = Mono.deferContextual { context ->
        val auth = authenticated(context)
        Mono.just(use(auth.client, auth.view))
    }

    internal fun batchConcurrency(team: UUID, key: UUID?): Mono<CustomerConcurrencyAccess> =
        Mono.fromSupplier { CustomerConcurrencyAccess(key, currentSnapshot().customerRules[team]) }

    internal fun authorize(headers: HttpHeaders, model: String, api: String): Mono<ModelAccess> =
        Mono.deferContextual { Mono.just(authorize(it, headers, model, api)) }

    internal fun authorize(context: ContextView, headers: HttpHeaders, model: String, api: String): ModelAccess {
        val (client, current) = authenticated(context)
        if (!client.permits(model) || model !in current.access.teamModels()[client.teamId()].orEmpty()) {
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "Model is unavailable to this team")
        }
        return ModelAccess(client, current.access.publicationEndpoints()[model], current.customerRules[client.teamId()],
            current.pools.select(model, api, client, headers.businessId()))
    }

    internal fun identity(): Mono<AccessSnapshot.Client> = withAccess { client, _ -> client }
    internal fun owner(): Mono<String> = identity().map { it.teamId().toString() }

    internal fun visible(headers: HttpHeaders, local: GatewayModels): Mono<List<String>> = withAccess { client, current ->
        val grants = current.access.teamModels()[client.teamId()].orEmpty()
        val business = headers.businessId()
        local.byName.values.filter { model ->
            client.permits(model.name) && model.name in grants && model.apis.any { api ->
                val access = ModelAccess(client, current.access.publicationEndpoints()[model.name],
                    pool = current.pools.select(model.name, api, client, business))
                access.candidates(model, api).isNotEmpty()
            }
        }.map { it.name }
    }

    internal fun order(client: AccessSnapshot.Client, model: String, api: String, candidates: List<String>,
                       deadline: Long, businessId: String?): Mono<CandidateOrder> {
        val original = CandidateOrder(candidates)
        if (!client.retryEnabled() || !client.affinityEnabled() || candidates.size < 2 || !timeForAffinity(deadline)) return Mono.just(original)
        return affinity.preference(GatewayAffinity.Key(client.keyId(), model, api, client.revision(), businessId.orEmpty())).map {
            val endpoint = it.endpointId()
            when (endpoint) {
                null -> original
                candidates.first() -> CandidateOrder(candidates, endpoint)
                in candidates -> CandidateOrder(listOf(endpoint) + candidates.filterNot { other -> other == endpoint }, endpoint)
                else -> original
            }
        }
    }

    private fun timeForAffinity(deadline: Long) = deadline - System.currentTimeMillis() > timeout.toMillis()

    internal fun remember(client: AccessSnapshot.Client, model: String, api: String, endpoint: String, attempt: AttemptRef, businessId: String?) =
        affinity.remember(GatewayAffinity.Key(client.keyId(), model, api, client.revision(), businessId.orEmpty()), endpoint, attempt)
}
