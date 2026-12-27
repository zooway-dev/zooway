package org.zooway.gateway.api

import org.zooway.gateway.api.paths.DiagnosticEndpoints
import org.zooway.common.http.PageResponse
import org.zooway.gateway.diagnostics.OperatorDiagnostics
import org.zooway.gateway.diagnostics.OperatorInvocation
import org.zooway.gateway.diagnostics.ProbeInput
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ServerWebExchange

@RestController
internal class ProviderDiagnosticsController(private val diagnostics: OperatorDiagnostics) {
    @PostMapping(DiagnosticEndpoints.INVOKE)
    fun invoke(exchange: ServerWebExchange, @RequestBody input: OperatorInvocation) =
        diagnostics.invoke(exchange, input).map(PageResponse::success)

    @PostMapping(DiagnosticEndpoints.BASE)
    fun chat(exchange: ServerWebExchange, @RequestBody body: tools.jackson.databind.node.ObjectNode) =
        invoke(exchange, OperatorInvocation(publicModel = body.path("model").asString(""),
            body = body, stream = body.path("stream").asBoolean(false)))

    @GetMapping(DiagnosticEndpoints.PRESET_CREDENTIALS)
    fun presetCredentials(exchange: ServerWebExchange) =
        diagnostics.presetCredentials(exchange).map(PageResponse::success)

    @GetMapping(DiagnosticEndpoints.AZURE_IDENTITIES)
    fun azureIdentities(exchange: ServerWebExchange, @RequestParam host: String) =
        diagnostics.azureIdentities(exchange, host).map(PageResponse::success)

    @PostMapping(DiagnosticEndpoints.DISCOVER_MODELS)
    fun discover(exchange: ServerWebExchange, @PathVariable providerId: String,
                 @RequestParam(required = false) expectedRevision: Long?) =
        diagnostics.discover(exchange, providerId, expectedRevision).map(PageResponse::success)

    // Distinct path: a new console must never trigger a paid probe against an older Gateway.
    @PostMapping(DiagnosticEndpoints.ESTIMATE)
    fun estimate(exchange: ServerWebExchange, @PathVariable id: String, @RequestBody input: ProbeInput) =
        diagnostics.probe(exchange, id, input.copy(confirmation = null)).map(PageResponse::success)

    @PostMapping(DiagnosticEndpoints.PROBE)
    fun probe(exchange: ServerWebExchange, @PathVariable id: String, @RequestBody input: ProbeInput) =
        diagnostics.probe(exchange, id, input).map(PageResponse::success)

    @PostMapping(DiagnosticEndpoints.TRIAL_SYNC)
    fun syncForTrial(exchange: ServerWebExchange, @PathVariable id: String, @RequestBody input: tools.jackson.databind.node.ObjectNode) =
        diagnostics.syncForTrial(exchange, id, input).map(PageResponse::success)

    @PostMapping(DiagnosticEndpoints.TRIAL)
    fun trial(exchange: ServerWebExchange, @PathVariable id: String, @RequestBody input: tools.jackson.databind.node.ObjectNode) =
        diagnostics.trial(exchange, id, input).map(PageResponse::success)
}
