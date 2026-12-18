package org.zooway.gateway.customerconcurrency

import org.zooway.common.config.HttpClientPools
import org.zooway.common.concurrency.CustomerConcurrency.*
import org.zooway.gateway.config.GatewayAccountSettings
import org.zooway.gateway.control.controlRequestTrace
import java.time.Duration
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.WebClientResponseException
import reactor.core.publisher.Mono
import reactor.util.retry.Retry

internal interface CustomerConcurrencyControl {
    fun acquire(request: Acquire): Mono<Reply>
    fun release(request: Release): Mono<Void>
    fun report(sample: UsageSample): Mono<Void>
}

@Component
internal class HttpCustomerConcurrencyControl(
    pools: HttpClientPools, accountsConfig: GatewayAccountSettings
) : CustomerConcurrencyControl {
    private val timeout = accountsConfig.timeout

    private val http = pools.controlClient().baseUrl(accountsConfig.controlUrl.toString()).filter(controlRequestTrace).defaultHeaders { it.setBearerAuth(accountsConfig.serviceToken) }.build()

    override fun acquire(request: Acquire): Mono<Reply> = Mono.defer {
        val left = request.deadlineMs() - System.currentTimeMillis()
        if (left <= 0) Mono.error(java.util.concurrent.TimeoutException()) else
            http.post().uri("/internal/customer-concurrency/acquire").bodyValue(request).retrieve().bodyToMono(Reply::class.java)
                .switchIfEmpty(Mono.error { IllegalStateException("Empty customer-concurrency response") })
                .timeout(minOf(timeout, Duration.ofMillis(left)))
    }.retryWhen(retry)

    override fun release(request: Release): Mono<Void> = http.post().uri("/internal/customer-concurrency/release")
        .bodyValue(request).retrieve().toBodilessEntity().timeout(timeout).then().retryWhen(retry)

    override fun report(sample: UsageSample): Mono<Void> = http.post().uri("/internal/customer-concurrency/usage")
        .bodyValue(sample).retrieve().toBodilessEntity().timeout(timeout).then()

    // Each retransmission carries the original operation ID or the same absolute remaining count.
    private val retry = Retry.max(1).filter { it !is WebClientResponseException || it.statusCode.is5xxServerError }
}
