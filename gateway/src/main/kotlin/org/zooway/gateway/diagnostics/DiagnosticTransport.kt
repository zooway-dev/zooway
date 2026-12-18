package org.zooway.gateway.diagnostics

import org.zooway.common.config.HttpClientPools
import org.zooway.common.config.DelegationSettings
import org.zooway.common.delegation.*
import org.zooway.common.observability.AttemptRef
import org.zooway.gateway.config.GatewaySettings
import java.time.Duration
import java.util.concurrent.TimeoutException
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Mono
import tools.jackson.databind.node.ObjectNode

internal fun <T : Any> Mono<T>.withinMetadataTimeout(timeout: Duration): Mono<T> =
    timeout(timeout).onErrorMap(TimeoutException::class.java) { ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "Diagnostic metadata timed out", it) }

@Component
internal class DiagnosticTransport(private val diagnostics: DiagnosticDelegation?, private val probes: ProbeDelegation?,
                                  pools: HttpClientPools, gateway: GatewaySettings, delegation: DelegationSettings) {
    private val metadataTimeout = gateway.diagnosticMetadataTimeout
    private val remote = pools.internalClient().baseUrl(gateway.protocolBaseUrl.toString())
        .codecs { it.defaultCodecs().maxInMemorySize(16 * 1024 * 1024) }
        .defaultHeaders { it.setBearerAuth(delegation.gatewayToken) }.build()

    fun prepare(call: DiagnosticCall, ref: AttemptRef, deadline: Long): Mono<ObjectNode> =
        diagnostics?.let { Mono.fromCallable { it.prepare(call) } }
            ?: post("provider-diagnostics/prepare", call, ref, deadline).withinMetadataTimeout(metadataTimeout)

    fun plan(target: ProbeTarget, ref: AttemptRef, deadline: Long): Mono<ObjectNode> =
        probes?.let { Mono.fromCallable { it.plan(target) } }
            ?: post("provider-probes/plan", target, ref, deadline).withinMetadataTimeout(metadataTimeout)

    fun discover(target: ProviderDiscoveryTarget, ref: AttemptRef, deadline: Long): Mono<ObjectNode> =
        (probes?.discover(target) ?: post("provider-probes/discover-models", target, ref, deadline))
            .withinMetadataTimeout(Duration.ofMillis((deadline - System.currentTimeMillis()).coerceAtLeast(1)))

    fun execute(call: DiagnosticCall, ref: AttemptRef, deadline: Long): Mono<ObjectNode> =
        diagnostics?.execute(call, ref, deadline) ?: post("provider-diagnostics", call, ref, deadline)

    private fun post(path: String, input: Any, ref: AttemptRef, deadline: Long) = remote.post().uri("/internal/$path")
        .headers {
            it.set("X-Request-Id", ref.requestId())
            it.set("X-Attempt-Id", ref.attemptId())
            it.set("X-Request-Deadline-Ms", deadline.toString())
        }.bodyValue(input).retrieve().onStatus({ it.isError }) { Mono.just(ResponseStatusException(it.statusCode())) }
        .bodyToMono(ObjectNode::class.java)
}
