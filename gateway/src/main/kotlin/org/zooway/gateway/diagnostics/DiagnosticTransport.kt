package org.zooway.gateway.diagnostics

import org.zooway.common.i18n.UiLanguage
import org.zooway.common.config.HttpClientPools
import org.zooway.common.config.DelegationSettings
import org.zooway.common.delegation.*
import org.zooway.common.observability.AttemptRef
import org.zooway.gateway.config.GatewaySettings
import java.time.Duration
import java.util.concurrent.TimeoutException
import org.springframework.http.HttpStatus
import org.springframework.http.HttpHeaders
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Mono
import tools.jackson.databind.node.ObjectNode

internal fun <T : Any> Mono<T>.withinMetadataTimeout(timeout: Duration, language: UiLanguage): Mono<T> =
    timeout(timeout).onErrorMap(TimeoutException::class.java) { ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, language.text("probe.timeout"), it) }

@Component
internal class DiagnosticTransport(private val diagnostics: DiagnosticDelegation?, private val probes: ProbeDelegation?,
                                  pools: HttpClientPools, gateway: GatewaySettings, delegation: DelegationSettings) {
    private val metadataTimeout = gateway.diagnosticMetadataTimeout
    private val remote = pools.internalClient().baseUrl(gateway.protocolBaseUrl.toString())
        .codecs { it.defaultCodecs().maxInMemorySize(16 * 1024 * 1024) }
        .defaultHeaders { it.setBearerAuth(delegation.gatewayToken) }.build()

    fun prepare(call: DiagnosticCall, ref: AttemptRef, deadline: Long, language: UiLanguage = UiLanguage.ZH_CN): Mono<ObjectNode> =
        if (call.prompt.length > DIAGNOSTIC_PROMPT_LIMIT)
            Mono.error(ResponseStatusException(HttpStatus.BAD_REQUEST, language.text("probe.promptLimit")))
        else diagnostics?.let { Mono.fromCallable { it.prepare(call, language) } }
            ?: post("provider-diagnostics/prepare", call, ref, deadline, language).withinMetadataTimeout(metadataTimeout, language)

    fun plan(target: ProbeTarget, ref: AttemptRef, deadline: Long, language: UiLanguage = UiLanguage.ZH_CN): Mono<ObjectNode> =
        probes?.let { Mono.fromCallable { it.plan(target, language) } }
            ?: post("provider-probes/plan", target, ref, deadline, language).withinMetadataTimeout(metadataTimeout, language)

    fun presetCredentials(ref: AttemptRef, language: UiLanguage): Mono<ObjectNode> =
        probes?.let { Mono.fromCallable { it.presetCredentials() } }
            ?: post("provider-probes/preset-credentials", emptyMap<String, String>(), ref,
                System.currentTimeMillis() + metadataTimeout.toMillis(), language).withinMetadataTimeout(metadataTimeout, language)

    fun azureIdentities(host: String, ref: AttemptRef, language: UiLanguage): Mono<ObjectNode> =
        probes?.let { Mono.fromCallable { it.azureIdentities(host) } }
            ?: post("provider-probes/azure-identities", mapOf("host" to host), ref,
                System.currentTimeMillis() + metadataTimeout.toMillis(), language).withinMetadataTimeout(metadataTimeout, language)

    fun syncForTrial(revision: Long, ref: AttemptRef, language: UiLanguage): Mono<Void> =
        (probes?.syncForTrial(revision) ?: post("provider-probes/trial-sync", revision, ref,
            System.currentTimeMillis() + metadataTimeout.toMillis(), language).then())
            .timeout(metadataTimeout)
            .onErrorMap { ResponseStatusException(HttpStatus.PRECONDITION_FAILED, language.text("trial.sync")) }

    fun discover(target: ProviderDiscoveryTarget, ref: AttemptRef, deadline: Long, language: UiLanguage = UiLanguage.ZH_CN): Mono<ObjectNode> =
        (probes?.discover(target, language) ?: post("provider-probes/discover-models", target, ref, deadline, language))
            .withinMetadataTimeout(Duration.ofMillis((deadline - System.currentTimeMillis()).coerceAtLeast(1)), language)

    fun execute(call: DiagnosticCall, ref: AttemptRef, deadline: Long, language: UiLanguage = UiLanguage.ZH_CN): Mono<ObjectNode> =
        diagnostics?.execute(call, ref, deadline, language) ?: post(
            if (call.trial == null) "provider-diagnostics" else "provider-diagnostics/trial", call, ref, deadline, language)

    private fun post(path: String, input: Any, ref: AttemptRef, deadline: Long, language: UiLanguage) = remote.post().uri("/internal/$path")
        .headers {
            it.set(HttpHeaders.ACCEPT_LANGUAGE, language.tag)
            it.set("X-Request-Id", ref.requestId())
            it.set("X-Attempt-Id", ref.attemptId())
            it.set("X-Request-Deadline-Ms", deadline.toString())
        }.bodyValue(input).retrieve().onStatus({ it.isError }) { Mono.just(ResponseStatusException(it.statusCode())) }
        .bodyToMono(ObjectNode::class.java)
}
