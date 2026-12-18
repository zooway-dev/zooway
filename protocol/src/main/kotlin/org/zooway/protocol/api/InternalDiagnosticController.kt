package org.zooway.protocol.api

import org.zooway.common.delegation.DiagnosticCall
import org.zooway.common.delegation.ProbeTarget
import org.zooway.common.delegation.ProviderDiscoveryTarget
import org.zooway.common.observability.AttemptRef
import org.zooway.protocol.diagnostics.ProviderDiagnostics
import org.zooway.protocol.diagnostics.ProviderProbes
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Mono
import tools.jackson.databind.node.ObjectNode

@RestController
internal class InternalDiagnosticController(private val diagnostics: ProviderDiagnostics, private val probes: ProviderProbes) {
    @PostMapping("/internal/provider-probes/discover-models")
    fun discover(@RequestBody target: ProviderDiscoveryTarget): Mono<ObjectNode> = probes.discover(target)

    @PostMapping("/internal/provider-probes/plan")
    fun plan(@RequestBody target: ProbeTarget): ObjectNode = probes.plan(target)

    @PostMapping("/internal/provider-diagnostics/prepare")
    fun prepare(@RequestBody call: DiagnosticCall): ObjectNode = diagnostics.prepare(call)

    @PostMapping("/internal/provider-diagnostics")
    fun invoke(@RequestHeader("X-Request-Deadline-Ms") deadline: Long, @RequestBody call: DiagnosticCall): Mono<ObjectNode> =
        Mono.deferContextual { ctx ->
            val attempt = ctx.getOrEmpty<AttemptRef>(AttemptRef::class.java).orElseThrow { ResponseStatusException(HttpStatus.BAD_REQUEST) }
            diagnostics.execute(call, attempt, minOf(deadline, System.currentTimeMillis() + 300_000))
        }
}
