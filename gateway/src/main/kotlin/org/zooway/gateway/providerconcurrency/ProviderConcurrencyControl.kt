package org.zooway.gateway.providerconcurrency

import org.zooway.common.config.HttpClientPools
import org.zooway.common.concurrency.ProviderConcurrency
import org.zooway.gateway.config.GatewayAccountSettings
import org.zooway.gateway.config.ProviderConcurrencySettings
import org.zooway.gateway.control.controlRequestTrace
import java.util.concurrent.atomic.AtomicReference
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

/** Many candidates can wait for one Control operation, each with its own deadline and cancellation. */
internal class SharedControlCall {
    private val current = AtomicReference<Mono<Void>?>()

    fun run(operation: () -> Mono<Void>): Mono<Void> = Mono.defer {
        current.get()?.let { return@defer it }
        lateinit var shared: Mono<Void>
        // Release before notifying waiters: a stale-round response may need a new grant in their continuation.
        shared = Mono.defer(operation).doOnTerminate { current.compareAndSet(shared, null) }.cache()
        current.compareAndExchange(null, shared) ?: shared
    }
}
