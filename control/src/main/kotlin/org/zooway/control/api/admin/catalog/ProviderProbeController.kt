package org.zooway.control.api.admin.catalog

import org.zooway.control.accounts.CatalogTokens
import org.zooway.control.catalog.channel.EndpointDiagnosticService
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
) {
    @GetMapping("/admin/catalog/endpoints/{id}/probe/receipt")
    fun receipt(request: HttpServletRequest, @PathVariable id: String, @RequestParam requestId: UUID,
                @RequestParam(required = false) taskId: String?): Map<String, Any?> {
        credentials.admin(request)
        return mapOf("receipt" to probes.receipt(id, requestId, taskId))
    }

    @GetMapping("/admin/catalog/endpoints/{id}/probe")
    fun last(request: HttpServletRequest, @PathVariable id: String): JsonNode {
        credentials.admin(request)
        return probes.withReceipt(id, diagnostics.last(id))
    }
}
