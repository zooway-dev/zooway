package org.zooway.gateway.api

import org.zooway.gateway.api.paths.DiagnosticEndpoints
import org.zooway.common.http.PageResponse
import org.zooway.gateway.diagnostics.OperatorDiagnostics
import org.zooway.gateway.diagnostics.OperatorInvocation
import org.zooway.gateway.diagnostics.ProbeInput
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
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

    @PostMapping(DiagnosticEndpoints.DISCOVER_MODELS)
    fun discover(exchange: ServerWebExchange, @PathVariable providerId: String) =
        diagnostics.discover(exchange, providerId).map(PageResponse::success)

    // Distinct path: a new console must never trigger a paid probe against an older Gateway.
    @PostMapping(DiagnosticEndpoints.ESTIMATE)
    fun estimate(exchange: ServerWebExchange, @PathVariable id: String, @RequestBody input: ProbeInput) =
        diagnostics.probe(exchange, id, input.copy(confirmation = null)).map(PageResponse::success)

    @PostMapping(DiagnosticEndpoints.PROBE)
    fun probe(exchange: ServerWebExchange, @PathVariable id: String, @RequestBody input: ProbeInput) =
        diagnostics.probe(exchange, id, input).map(PageResponse::success)
}
