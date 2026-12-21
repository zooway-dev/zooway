package org.zooway.gateway.realtime

import org.zooway.common.config.HttpClientPools
import org.zooway.common.config.DelegationSettings
import org.zooway.common.delegation.REALTIME_API
import org.zooway.common.delegation.RealtimeCall
import org.zooway.common.delegation.RealtimeDelegation
import org.zooway.common.delegation.RealtimeWebSocket
import org.zooway.gateway.access.ManagedAccess
import org.zooway.gateway.access.ModelAccess
import org.zooway.gateway.billing.WalletAdmission
import org.zooway.gateway.config.GatewaySettings
import org.zooway.gateway.observability.GatewayAttempts
import org.zooway.gateway.observability.GatewayRequestLifecycle
import org.zooway.gateway.routing.GatewayConcurrency
import org.zooway.gateway.routing.GatewayModels
import java.time.Duration
import org.springframework.http.HttpStatus
import org.zooway.gateway.billing.admitBilling
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono

@Component
internal class RealtimeGateway(
    private val models: GatewayModels, private val accounts: ManagedAccess, private val wallet: WalletAdmission,
    private val concurrency: GatewayConcurrency, private val lifecycle: GatewayRequestLifecycle, private val embedded: RealtimeDelegation?,
    private val pools: HttpClientPools, gateway: GatewaySettings, delegation: DelegationSettings,
    private val slot: org.zooway.common.slots.SlotAdmission? = null
) {
    private val protocolUrl = gateway.protocolBaseUrl
    private val protocolToken = delegation.gatewayToken
    private val requestTimeout = gateway.requestTimeout

    fun connect(exchange: ServerWebExchange): Mono<Void> = Mono.deferContextual { context ->
        RealtimeWebSocket.validate(exchange)
        val attempts = context.get<GatewayAttempts>(GatewayAttempts::class.java)
        val deadline = attempts.startedAt.toEpochMilli() + requestTimeout.toMillis()
        val name = exchange.request.queryParams["model"]?.singleOrNull()?.takeUnless { it.isBlank() }
            ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Expected one public model")
        accounts.authorize(exchange.request.headers, name, REALTIME_API)
            .beforeDeadline(exchange, deadline).flatMap { access -> open(exchange, attempts, name, deadline, access) }
    }

    private fun open(exchange: ServerWebExchange, attempts: GatewayAttempts, name: String, deadline: Long, access: ModelAccess): Mono<Void> {
        val model = models.byName[name]
        val endpoints = model?.let { access.candidates(it, REALTIME_API) }.orEmpty()
        if (endpoints.isEmpty()) throw ResponseStatusException(HttpStatus.FORBIDDEN)
        val client = access.client
        attempts.client = client
        attempts.publicModel = name
        val call = RealtimeCall(attempts.current, name, deadline, client.teamId(), client.userId(), client.keyId())
        return concurrency.withEndpoint(access.concurrency, name, endpoints, deadline) { endpoint ->
            wallet.realtime(call.funding(endpoint, attempts.startedAt)) { limits ->
                lifecycle.routeSelected(name, endpoint, call.attempt, REALTIME_API, attempts, access.pool?.source)
                attempts.beginDispatch()
                // Both transports complete when the frame relay ends (close, failure, cancellation, or the session deadline).
                val delegation = call.copy(limits=limits)
                embedded?.execute(exchange, endpoint, delegation) ?: RealtimeWebSocket.delegate(exchange, protocolUrl, endpoint, delegation, protocolToken,
                    pools.internal, slot?.let { RealtimeWebSocket.frameGuard(it::ready) })
            }.admitBilling(endpoint).beforeDeadline(exchange, deadline)
        }
    }

    private fun <T : Any> Mono<T>.beforeDeadline(exchange: ServerWebExchange, deadline: Long): Mono<T> {
        val remaining = Duration.ofMillis((deadline - System.currentTimeMillis()).coerceAtLeast(0))
        return timeout(RealtimeWebSocket.deadlineSignal(exchange, remaining), Mono.error { ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT) })
    }
}
