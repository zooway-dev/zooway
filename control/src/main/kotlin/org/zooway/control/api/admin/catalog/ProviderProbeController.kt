package org.zooway.control.api.admin.catalog

import org.zooway.control.accounts.CatalogTokens
import org.zooway.control.accounts.operator
import org.zooway.control.catalog.channel.EndpointDiagnosticService
import org.zooway.control.diagnostics.EndpointProbeFacade
import org.zooway.control.diagnostics.EndpointProbeQuery
import jakarta.servlet.http.HttpServletRequest
import java.util.UUID
import org.springframework.web.bind.annotation.*
import tools.jackson.databind.JsonNode

@RestController
internal class ProviderProbeController(
    private val credentials: CatalogTokens,
    private val diagnostics: EndpointDiagnosticService,
    private val probes: EndpointProbeQuery,
    private val preview: EndpointProbeFacade,
) {
    @GetMapping("/admin/diagnostics/endpoints/{id}/readiness")
    fun readiness(request: HttpServletRequest, @PathVariable id: String, @RequestParam protocol: String,
                  @RequestParam publicModel: String) =
        preview.readiness(request.operator().userId, id, protocol, publicModel)

    @GetMapping("/admin/catalog/endpoints/{id}/probe/receipt")
    fun receipt(request: HttpServletRequest, @PathVariable id: String, @RequestParam requestId: UUID,
                @RequestParam(required = false) taskId: String?): Map<String, Any?> {
        credentials.admin(request)
        return mapOf("receipt" to probes.receipt(id, requestId, taskId))
    }

    @GetMapping("/admin/catalog/endpoints/{id}/probe")
    fun last(request: HttpServletRequest, @PathVariable id: String): JsonNode {
        val actor = request.operator()
        return probes.visibleReport(id, diagnostics.last(id), actor.catalog)
    }
}
