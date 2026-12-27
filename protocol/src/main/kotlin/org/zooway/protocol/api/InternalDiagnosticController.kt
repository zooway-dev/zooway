package org.zooway.protocol.api

import org.zooway.common.i18n.UiLanguage
import org.zooway.common.delegation.DiagnosticCall
import org.zooway.common.delegation.ProbeTarget
import org.zooway.common.delegation.ProviderDiscoveryTarget
import org.zooway.common.observability.AttemptRef
import org.zooway.protocol.diagnostics.ProviderDiagnostics
import org.zooway.protocol.diagnostics.ProviderProbes
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Mono
import tools.jackson.databind.node.ObjectNode

@RestController
internal class InternalDiagnosticController(private val diagnostics: ProviderDiagnostics, private val probes: ProviderProbes) {
    @PostMapping("/internal/provider-probes/preset-credentials")
    fun presetCredentials(): ObjectNode = probes.presetCredentials()

    @PostMapping("/internal/provider-probes/azure-identities")
    fun azureIdentities(@RequestBody input: ObjectNode): ObjectNode = probes.azureIdentities(input.path("host").asString(""))

    @PostMapping("/internal/provider-probes/trial-sync")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun syncForTrial(@RequestBody revision: Long): Mono<Void> = probes.syncForTrial(revision)

    @PostMapping("/internal/provider-probes/discover-models")
    fun discover(@RequestBody target: ProviderDiscoveryTarget,
                 @RequestHeader(HttpHeaders.ACCEPT_LANGUAGE, required = false) language: String?): Mono<ObjectNode> =
        probes.discover(target, UiLanguage.from(language))

    @PostMapping("/internal/provider-probes/plan")
    fun plan(@RequestBody target: ProbeTarget,
             @RequestHeader(HttpHeaders.ACCEPT_LANGUAGE, required = false) language: String?): ObjectNode =
        probes.plan(target, UiLanguage.from(language))

    @PostMapping("/internal/provider-diagnostics/prepare")
    fun prepare(@RequestBody call: DiagnosticCall,
                @RequestHeader(HttpHeaders.ACCEPT_LANGUAGE, required = false) language: String?): ObjectNode =
        diagnostics.prepare(call, UiLanguage.from(language))

    // A previous Protocol release cannot validate a trial revision. Its missing URL must fail closed.
    @PostMapping("/internal/provider-diagnostics", "/internal/provider-diagnostics/trial")
    fun invoke(@RequestHeader("X-Request-Deadline-Ms") deadline: Long, @RequestBody call: DiagnosticCall,
               @RequestHeader(HttpHeaders.ACCEPT_LANGUAGE, required = false) language: String?): Mono<ObjectNode> =
        Mono.deferContextual { ctx ->
            val attempt = ctx.getOrEmpty<AttemptRef>(AttemptRef::class.java).orElseThrow { ResponseStatusException(HttpStatus.BAD_REQUEST) }
            diagnostics.execute(call, attempt, minOf(deadline, System.currentTimeMillis() + 300_000), UiLanguage.from(language))
        }
}
