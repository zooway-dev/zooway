package org.zooway.common.catalog

import org.zooway.common.config.HttpClientPools
import org.zooway.common.config.ControlClientSettings
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.Scheduled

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
    private var etag: String? = null
    private val validator = consumers.filterIsInstance<EndpointValidationResults>().singleOrNull()

    override fun afterSingletonsInstantiated() = refresh()

    @Scheduled(fixedDelayString = "\${control.catalog.refresh-interval:\${CONTROL_CATALOG_REFRESH_INTERVAL:30s}}",
        initialDelayString = "\${control.catalog.refresh-interval:\${CONTROL_CATALOG_REFRESH_INTERVAL:30s}}")
    fun refresh() {
        try {
            if (load()) load() // Install the newly approved routes without waiting a second polling interval.
        } catch (ex: Exception) {
            log.warn("Control catalog refresh failed ({})", ex.message)
        }
    }

    /** A newly saved provider can be discovered before the next scheduled refresh. This independent
     * read never installs an older snapshot over the scheduler's current revision. */
    fun readSnapshot() = http.get().uri("/internal/catalog/snapshot").retrieve()
        .bodyToMono(RuntimeCatalog::class.java).timeout(timeout)

    private fun load(): Boolean {
        val request = http.get().uri("/internal/catalog/snapshot")
        etag?.let { request.header(HttpHeaders.IF_NONE_MATCH, it) }
        val reply = request.retrieve().toEntity(RuntimeCatalog::class.java).block(timeout) ?: return false
        if (reply.statusCode == HttpStatus.NOT_MODIFIED) return false
        val catalog = requireNotNull(reply.body) { "Empty Control catalog response" }
        val installs = consumers.map { it.prepare(catalog) }
        installs.forEach { it() }
        val checks = validator?.endpointChecks.orEmpty()
        if (checks.isNotEmpty()) {
            http.put().uri("/internal/catalog/validation/{revision}", catalog.revision()).bodyValue(checks)
                .retrieve().toBodilessEntity().block(timeout)
        }
        etag = reply.headers.eTag
        log.info("Loaded Control catalog revision={} endpoints={} publications={}", catalog.revision(), catalog.endpoints().size, catalog.publications().size)
        return checks.isNotEmpty()
    }
}
