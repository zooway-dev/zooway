package org.zooway.gateway.providerconcurrency

import org.zooway.common.config.HttpClientPools
import org.zooway.common.concurrency.ProviderConcurrency
import org.zooway.gateway.config.GatewayAccountSettings
import org.zooway.gateway.config.ProviderConcurrencySettings
import org.zooway.gateway.control.controlRequestTrace
import org.springframework.stereotype.Component
import reactor.core.publisher.Mono

internal interface ProviderConcurrencyControl {
    fun refresh(request: ProviderConcurrency.Refresh): Mono<ProviderConcurrency.Snapshot>
    fun grant(request: ProviderConcurrency.Grant): Mono<ProviderConcurrency.Reply>
}

@Component
internal class HttpProviderConcurrencyControl(
    pools: HttpClientPools, accountsConfig: GatewayAccountSettings, shares: ProviderConcurrencySettings
) : ProviderConcurrencyControl {
    private val timeout = shares.timeout

    private val http = pools.controlClient().baseUrl(accountsConfig.controlUrl.toString()).filter(controlRequestTrace)
        .defaultHeaders { it.setBearerAuth(accountsConfig.serviceToken) }.codecs { it.defaultCodecs().maxInMemorySize(accountsConfig.maxSnapshotSize.toBytes().toInt()) }.build()

    init { require(timeout.isPositive) { "gateway.provider-concurrency.timeout must be positive" } }

    override fun refresh(request: ProviderConcurrency.Refresh) = post("/internal/provider-concurrency/refresh", request, ProviderConcurrency.Snapshot::class.java)
    override fun grant(request: ProviderConcurrency.Grant) = post("/internal/provider-concurrency/grants", request, ProviderConcurrency.Reply::class.java)

    private fun <T : Any> post(path: String, body: Any, type: Class<T>): Mono<T> =
        http.post().uri(path).bodyValue(body).retrieve().bodyToMono(type)
            .switchIfEmpty(Mono.error { IllegalStateException("Empty provider concurrency reply") }).timeout(timeout)
}
