package org.zooway.control.providerconcurrency

import org.springframework.stereotype.Service

@Service
internal class ProviderPoolService(private val limits: ProviderLimitRepo, private val manager: ProviderPoolManager) {
    fun list() = limits.list()

    fun save(providerConcurrencyKey: String, config: ProviderConcurrencyConfig) = manager.save(providerConcurrencyKey, config)

    fun remove(providerConcurrencyKey: String) = manager.remove(providerConcurrencyKey)
}
