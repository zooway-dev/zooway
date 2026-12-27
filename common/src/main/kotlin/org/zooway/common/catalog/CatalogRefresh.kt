package org.zooway.common.catalog

import org.zooway.common.concurrency.SharedControlCall
import org.zooway.common.config.HttpClientPools
import org.zooway.common.config.ControlClientSettings
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.Scheduled
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers

/** Prepare off the request path. Install only after every local consumer accepts the same snapshot. */
interface CatalogConsumer {
    fun prepare(catalog: RuntimeCatalog): () -> Unit
}

interface EndpointValidationResults {
    val endpointChecks: List<RuntimeCatalog.EndpointCheck>
    val managedCredentialIssue: String?
}

@Configuration(proxyBeanMethods = false)
@EnableScheduling
class CatalogRefresh(
    private val consumers: List<CatalogConsumer>,
    pools: HttpClientPools, controlConfig: ControlClientSettings
) : SmartInitializingSingleton {
    private val url = controlConfig.baseUrl
    private val token = controlConfig.catalogToken
    private val timeout = controlConfig.catalogTimeout

    private val log = LoggerFactory.getLogger(javaClass)
    private val http = pools.controlClient().baseUrl(url.toString())
        .defaultHeaders { if (token.isNotBlank()) it.setBearerAuth(token) }
        .codecs { it.defaultCodecs().maxInMemorySize(16 * 1024 * 1024) }.build()
    private val refreshing = SharedControlCall()
    private data class Ready(val revision: Long, val started: Long)
    @Volatile private var ready = Ready(-1, 0)
    // Only the single shared loader writes these. A validation failure must not acknowledge its ETag.
    private var appliedRevision = -1L
    private var etag: String? = null
    private val validator = consumers.filterIsInstance<EndpointValidationResults>().singleOrNull()

    override fun afterSingletonsInstantiated() = refresh()

    @Scheduled(fixedDelayString = "\${control.catalog.refresh-interval:\${CONTROL_CATALOG_REFRESH_INTERVAL:30s}}",
        initialDelayString = "\${control.catalog.refresh-interval:\${CONTROL_CATALOG_REFRESH_INTERVAL:30s}}")
    fun refresh() {
        try {
            synchronize().block()
        } catch (ex: Exception) {
            log.warn("Control catalog refresh failed ({})", ex.message)
        }
    }

    /** Called only after trial authorization. A newer installed revision still needs the caller's exact route check. */
    fun syncForTrial(revision: Long): Mono<Void> = Mono.defer {
        check(revision >= 0) { "Invalid catalog revision" }
        if (ready.revision >= revision) return@defer Mono.empty<Void>()
        val requested = System.nanoTime()
        synchronize(revision).then(Mono.defer {
            val latest = ready
            // We may have joined a poll that read Control before this request committed its new endpoint.
            if (latest.revision < revision && latest.started < requested) synchronize(revision) else Mono.empty()
        }).then(Mono.fromRunnable<Void> {
            check(ready.revision >= revision) { "Catalog revision not available" }
        })
    }.onErrorMap { IllegalStateException("Unable to synchronize the trial catalog", it) }

    // The existing loader performs blocking, time-bounded Control calls and builds every consumer's snapshot.
    // Keep both off the Netty event loop, including after a waiting request times out or disconnects.
    private fun synchronize(required: Long? = null): Mono<Void> = refreshing.run {
        Mono.fromRunnable<Void> {
            if (required != null && ready.revision >= required) return@fromRunnable
            val started = System.nanoTime()
            if (load()) {
                // Validation advances Control's revision. A second pending or unchanged view cannot prove approval.
                val validated = appliedRevision
                val pending = load()
                check(!pending && appliedRevision > validated) { "Approved catalog revision not available" }
            }
            ready = Ready(appliedRevision, started)
        }.subscribeOn(Schedulers.boundedElastic())
    }

    /** A newly saved provider can be discovered before the next scheduled refresh. This independent
     * read never installs an older snapshot over the scheduler's current revision. */
    fun readSnapshot() = http.get().uri("/internal/catalog/snapshot").retrieve()
        .bodyToMono(RuntimeCatalog::class.java).timeout(timeout)

    private fun load(): Boolean {
        val request = http.get().uri("/internal/catalog/snapshot")
        etag?.let { request.header(HttpHeaders.IF_NONE_MATCH, it) }
        val reply = checkNotNull(request.retrieve().toEntity(RuntimeCatalog::class.java).block(timeout))
        if (reply.statusCode == HttpStatus.NOT_MODIFIED) {
            check(etag != null) { "No matching local catalog" }
            return false
        }
        check(reply.statusCode == HttpStatus.OK) { "Unexpected catalog response" }
        val catalog = requireNotNull(reply.body) { "Empty Control catalog response" }
        check(catalog.revision() >= appliedRevision) { "Older catalog revision" }
        val installs = consumers.map { it.prepare(catalog) }
        etag = null
        appliedRevision = catalog.revision()
        installs.forEach { it() }
        val checks = validator?.endpointChecks.orEmpty()
        if (checks.isNotEmpty()) {
            val validation = http.put().uri("/internal/catalog/validation/{revision}", catalog.revision()).bodyValue(checks)
                .retrieve().toBodilessEntity().block(timeout)
            check(validation?.statusCode?.is2xxSuccessful == true) { "Catalog validation not acknowledged" }
        }
        etag = reply.headers.eTag.takeIf { checks.isEmpty() }
        log.info("Loaded Control catalog revision={} endpoints={} publications={}", catalog.revision(), catalog.endpoints().size, catalog.publications().size)
        return checks.isNotEmpty()
    }
}
