package org.zooway.control.providerconcurrency

import org.zooway.control.catalog.ModelCatalogRepo
import org.zooway.control.http.badInput
import org.zooway.control.http.missing
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException

@Service
internal class ProviderPoolManager(
    private val limits: ProviderLimitRepo,
    private val catalog: ModelCatalogRepo,
) {
    @Transactional
    fun save(providerConcurrencyKey: String, config: ProviderConcurrencyConfig) {
        if (providerConcurrencyKey.isBlank() || providerConcurrencyKey.length > 256 || providerConcurrencyKey.any(Char::isISOControl)) badInput("Invalid provider concurrency key")
        if ((config.total != null && config.total < 0) || (config.basePercent != null && config.basePercent !in 0..100) ||
            (config.grantPercent != null && config.grantPercent !in 1..100)) badInput("Expected total >= 0, basePercent 0..100 and grantPercent 1..100")
        val endpoints = config.endpoints
        if (endpoints != null) {
            if (endpoints.isEmpty() || endpoints.size != endpoints.toSet().size) badInput("Expected distinct provider concurrency endpoints")
            limits.createOrReopen(providerConcurrencyKey)
        }
        val changed = limits.update(providerConcurrencyKey, config)
        if (changed != 1) badInput("A new provider concurrency pool requires endpoints")
        if (endpoints != null) replaceEndpoints(providerConcurrencyKey, endpoints)
    }

    private fun replaceEndpoints(providerConcurrencyKey: String, endpoints: List<String>) {
        val ids = endpoints.toTypedArray()
        // Hold the pool row through the ownership check and both binding updates.
        val bound = catalog.lockPoolEndpoints(providerConcurrencyKey, ids)
        for (endpoint in endpoints) {
            val owner = bound[endpoint] ?: badInput("Unknown provider concurrency endpoint")
            if (owner.isNotEmpty() && owner != providerConcurrencyKey)
                throw ResponseStatusException(HttpStatus.CONFLICT, "Endpoint already assigned to a provider concurrency limit")
        }
        catalog.replacePoolEndpoints(providerConcurrencyKey, ids)
    }

    @Transactional
    fun remove(providerConcurrencyKey: String) {
        if (limits.remove(providerConcurrencyKey) == 0) missing()
        catalog.clearPoolEndpoints(providerConcurrencyKey)
    }
}
